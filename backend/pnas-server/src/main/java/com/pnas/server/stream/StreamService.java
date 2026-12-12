package com.pnas.server.stream;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.DerivedStore;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.Streams;
import com.pnas.server.files.VersionService;
import com.pnas.server.files.domain.FileVersion;
import com.pnas.server.job.JobService;
import com.pnas.server.stream.domain.TranscodeAsset;
import com.pnas.server.stream.domain.TranscodeStatus;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.pnas.server.stream.StreamTranscodeHandler.*;
import static com.pnas.server.stream.domain.TranscodeStatus.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Service
public class StreamService {

    public record TicketView(String ticket, Instant expiresAt, String mode, TranscodeStatus transcodeStatus,
                             String directUrl, String hlsUrl, List<String> profiles, String videoCodec,
                             String audioCodec, Integer width, Integer height, Long durationMs) {}

    public record StatusView(TranscodeStatus transcodeStatus, List<String> profiles, String videoCodec,
                             String audioCodec, Integer width, Integer height, Long durationMs, String error) {}

    record DirectPlayback(FilesService.ContentStream content, boolean ranged, MediaType contentType) {}

    record Segment(InputStream stream, long length) {}

    private final MaintenanceLock maintenance;
    private final StreamTicketService tickets;
    private final StreamNodeAccess access;
    private final FileVersionRepository versions;
    private final TranscodeAssetRepository assets;
    private final TranscodeService transcode;
    private final VersionService downloads;
    private final DerivedStore derived;
    private final JobService jobs;
    private final AuditService audit;

    StreamService(StreamTicketService tickets, StreamNodeAccess access, FileVersionRepository versions,
                  TranscodeAssetRepository assets, TranscodeService transcode, VersionService downloads,
                  DerivedStore derived, JobService jobs, AuditService audit, MaintenanceLock maintenance) {
        this.maintenance = maintenance;
        this.tickets = tickets;
        this.access = access;
        this.versions = versions;
        this.assets = assets;
        this.transcode = transcode;
        this.downloads = downloads;
        this.derived = derived;
        this.jobs = jobs;
        this.audit = audit;
    }

    @Transactional
    public TicketView issueTicket(SessionPrincipal me, UUID nodeId, boolean forceTranscode) {
        maintenance.sharedUntilCompletion();
        var issued = tickets.issueForSession(me, nodeId);
        var version = latestVersion(nodeId);
        assets.lock(TranscodeService.enqueueLock(version.getId()));
        var asset = assets.findByFileVersionId(version.getId()).orElse(null);
        if (asset == null || asset.getStatus() == FAILED
            || (asset.getStatus() == DIRECT && forceTranscode)
            || (asset.getStatus() == READY && !transcode.hasPublishedMaster(asset))) {
            asset = pendingAsset(nodeId, version, asset);
            enqueue(nodeId, version.getId(), forceTranscode, asset.getStatus() == DIRECT);
            asset.updateStatus(PENDING, List.of(), null);
        }

        StatusView status = viewOf(asset);
        String mode = switch (status.transcodeStatus()) {
            case READY -> "HLS";
            case DIRECT -> "DIRECT";
            default -> "TRANSCODING";
        };
        String base = "/api/v1/stream/" + nodeId + "/";
        String query = ticketQuery(issued.ticket());
        return new TicketView(issued.ticket(), issued.expiresAt(), mode, status.transcodeStatus(),
            base + "direct" + query, asset.getStatus() == READY ? base + HlsFiles.MASTER + query : null,
            status.profiles(), status.videoCodec(), status.audioCodec(), status.width(), status.height(), status.durationMs());
    }

    @Transactional
    public UUID triggerTranscode(SessionPrincipal me, UUID nodeId) {
        maintenance.sharedUntilCompletion();
        access.requireReadableFile(me, nodeId, null);
        var version = latestVersion(nodeId);
        assets.lock(TranscodeService.enqueueLock(version.getId()));
        var asset = pendingAsset(nodeId, version, assets.findByFileVersionId(version.getId()).orElse(null));
        UUID jobId = enqueue(nodeId, version.getId(), true, asset.getStatus() == DIRECT);
        if (asset.getStatus() != RUNNING && (asset.getStatus() != READY || !transcode.hasPublishedMaster(asset))) {
            asset.updateStatus(PENDING, List.of(), null);
        }
        audit.record(me.userId(), "STREAM_TRANSCODE_TRIGGER", "node", nodeId.toString(),
            Map.of("versionId", version.getId().toString(), "jobId", jobId.toString()));
        return jobId;
    }

    @Transactional(readOnly = true)
    public StatusView status(SessionPrincipal me, UUID nodeId) {
        access.requireReadableFile(me, nodeId, null);
        return viewOf(assets.findByFileVersionId(latestVersion(nodeId).getId()).orElse(null));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DirectPlayback direct(String ticket, UUID nodeId, String rangeHeader) {
        var principal = tickets.verifyTicket(ticket, nodeId);
        var version = latestVersion(nodeId);
        var download = downloads.downloadCurrent(principal, nodeId, version.getId(), rangeHeader);
        var spec = download.range();
        var contentType = MediaTypeFactory.getMediaType(version.getNode().getName())
            .filter(type -> type.getType().equals("video")).orElse(MediaType.APPLICATION_OCTET_STREAM);
        var content = new FilesService.ContentStream(download.stream(), download.totalSize(), spec.start(), spec.length());
        return new DirectPlayback(content, spec.ranged(), contentType);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String master(String ticket, UUID nodeId) throws IOException {
        maintenance.sharedUntilCompletion();
        tickets.verifyTicket(ticket, nodeId);
        return rewrite(readyDirectory(nodeId).resolve(HlsFiles.MASTER), HlsFiles.VARIANT_URI, ticket);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String variant(String ticket, UUID nodeId, String profile) throws IOException {
        maintenance.sharedUntilCompletion();
        tickets.verifyTicket(ticket, nodeId);
        return rewrite(variantDirectory(nodeId, profile).resolve(HlsFiles.INDEX), HlsFiles.SEGMENT, ticket);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Segment segment(String ticket, UUID nodeId, String profile, String segment) throws IOException {
        maintenance.sharedUntilCompletion();
        tickets.verifyTicket(ticket, nodeId);
        if (!HlsFiles.SEGMENT.matcher(segment).matches()) throw notFound();
        Path file = variantDirectory(nodeId, profile).resolve(segment);
        try {
            // 一次读取身份及响应长度。此处不持有文件句柄，回调未派发时无需清理。
            var expected = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!expected.isRegularFile() || expected.fileKey() == null || expected.size() <= 0) throw notFound();
            var input = Streams.lazyConcat(List.of(() -> transcode.openSegment(file, expected)));
            return new Segment(maintenance.protect(input), expected.size());
        } catch (NoSuchFileException e) {
            throw notFound();
        }
    }

    private Path readyDirectory(UUID nodeId) {
        var version = latestVersion(nodeId);
        var asset = assets.findByFileVersionId(version.getId()).filter(value -> value.getStatus() == READY)
            .orElseThrow(StreamService::notFound);
        Path directory = derived.transcodeDir(asset.getVersionSha());
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw notFound();
        return directory;
    }

    private Path variantDirectory(UUID nodeId, String profile) {
        if (!HlsFiles.PROFILE.matcher(profile).matches()) throw notFound();
        Path directory = readyDirectory(nodeId).resolve(profile);
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw notFound();
        return directory;
    }

    private static String rewrite(Path playlist, Pattern uri, String ticket) throws IOException {
        if (!HlsFiles.nonEmpty(playlist)) throw notFound();
        List<String> rewritten = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(playlist)) {
                String value = line.strip();
                if (value.isEmpty() || value.startsWith("#")) {
                    rewritten.add(line);
                } else {
                    if (!uri.matcher(value).matches()) throw notFound();
                    rewritten.add(value + ticketQuery(ticket));
                }
            }
        } catch (NoSuchFileException e) {
            throw notFound();
        }
        return String.join("\n", rewritten) + "\n";
    }

    private UUID enqueue(UUID nodeId, UUID versionId, boolean force, boolean direct) {
        return assets.findActiveJob(versionId.toString(), direct)
            .map(jobId -> {
                if (force) assets.forceJob(jobId);
                return jobId;
            })
            .orElseGet(() -> jobs.enqueue(TYPE, Map.of(NODE_ID, nodeId.toString(),
                VERSION_ID, versionId.toString(), FORCE, force)));
    }

    private TranscodeAsset pendingAsset(UUID nodeId, FileVersion version, TranscodeAsset existing) {
        return existing == null
            ? assets.save(new TranscodeAsset(version.getId(), nodeId, version.getManifestSha256()))
            : existing;
    }

    private FileVersion latestVersion(UUID nodeId) {
        return versions.findTopByNodeIdOrderByVersionNoDesc(nodeId).orElseThrow(StreamService::notFound);
    }

    private static StatusView viewOf(TranscodeAsset asset) {
        if (asset == null) return new StatusView(null, List.of(), null, null, null, null, null, null);
        return new StatusView(asset.getStatus(), asset.getProfiles(), asset.getVideoCodec(), asset.getAudioCodec(),
            asset.getWidth(), asset.getHeight(), asset.getDurationMs(), asset.getError());
    }

    private static String ticketQuery(String ticket) {
        return "?ticket=" + URLEncoder.encode(ticket, StandardCharsets.UTF_8);
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "播放资源不存在");
    }
}
