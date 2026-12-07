package com.pnas.server.stream;

import com.pnas.server.audit.AuditService;
import com.pnas.server.blobstore.DerivedStore;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.FilesService;
import com.pnas.server.stream.domain.TranscodeAsset;
import com.pnas.server.stream.domain.TranscodeStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.FileSystemUtils;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.pnas.server.stream.domain.TranscodeStatus.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Service
public class TranscodeService {

    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");

    private final TranscodeEngine engine;
    private final TranscodeAssetRepository assets;
    private final FileVersionRepository versions;
    private final FilesService files;
    private final DerivedStore derived;
    private final AuditService audit;
    private final DataSource dataSource;
    private final TransactionTemplate stateTransaction;
    private final Path tempRoot;
    private final int segmentSeconds;

    TranscodeService(TranscodeEngine engine, TranscodeAssetRepository assets, FileVersionRepository versions,
                     FilesService files, DerivedStore derived, AuditService audit, DataSource dataSource,
                     PlatformTransactionManager transactionManager, PnasProperties properties) {
        this.engine = engine;
        this.assets = assets;
        this.versions = versions;
        this.files = files;
        this.derived = derived;
        this.audit = audit;
        this.dataSource = dataSource;
        this.stateTransaction = new TransactionTemplate(transactionManager);
        this.stateTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tempRoot = properties.dataDir().resolve("tmp");
        this.segmentSeconds = properties.stream().hlsSegmentSeconds();
    }

    Map<String, Object> run(UUID jobId, UUID nodeId, UUID versionId, boolean force) throws IOException {
        String key = "stream.transcode:" + versionId;
        // 独立事务持有执行锁，RUNNING 和终态分别提交。等待时归还连接。
        for (;;) {
            try (var connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                try {
                    boolean acquired;
                    try (var lock = connection.prepareStatement("select pg_try_advisory_xact_lock(hashtextextended(?, 0))")) {
                        lock.setString(1, key);
                        try (var result = lock.executeQuery()) {
                            acquired = result.next() && result.getBoolean(1);
                        }
                    }
                    if (acquired) return process(jobId, nodeId, versionId, force);
                } finally {
                    connection.rollback();
                }
            } catch (SQLException e) {
                throw new IOException("无法持有版本转码锁");
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待版本转码锁时被中断");
            }
        }
    }

    @Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    void collectUnreferenced() throws IOException {
        Path root = derived.transcodeRoot();
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return;
        try (var shards = Files.list(root)) {
            for (Path shard : shards.filter(path -> Files.isDirectory(path, NOFOLLOW_LINKS)).toList()) {
                try (var bundles = Files.list(shard)) {
                    for (Path bundle : bundles.filter(path -> Files.isDirectory(path, NOFOLLOW_LINKS)).toList()) {
                        String sha = bundle.getFileName().toString();
                        if (!HASH.matcher(sha).matches() || !bundle.equals(derived.transcodeDir(sha))) continue;
                        collectBundle(bundle, sha);
                    }
                }
            }
        }
    }

    private void collectBundle(Path bundle, String sha) throws IOException {
        try {
            stateTransaction.executeWithoutResult(tx -> {
                assets.lock(publicationLock(sha));
                if (!versions.existsByManifestSha256(sha)) {
                    try {
                        FileSystemUtils.deleteRecursively(bundle);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    static String enqueueLock(UUID versionId) {
        return "stream.transcode.enqueue:" + versionId;
    }

    boolean hasPublishedMaster(TranscodeAsset asset) {
        try {
            return HlsFiles.nonEmpty(derived.transcodeDir(asset.getVersionSha()).resolve(HlsFiles.MASTER));
        } catch (IOException e) {
            return false;
        }
    }

    private Map<String, Object> process(UUID jobId, UUID nodeId, UUID versionId, boolean force) throws IOException {
        var source = stateTransaction.execute(tx -> versions.findById(versionId)
            .filter(version -> version.getNode().getId().equals(nodeId))
            .map(version -> new Source(nodeId, versionId, version.getManifestSha256(), version.getNode().getName()))
            .orElse(null));
        if (source == null) throw new IOException("待转码版本不存在");

        TranscodeStatus existing = stateTransaction.execute(tx -> {
            assets.lock(enqueueLock(versionId));
            var asset = assets.findByFileVersionId(versionId).orElse(null);
            if (asset == null) return null;
            if (asset.getStatus() == READY && hasPublishedMaster(asset)) return READY;
            if (asset.getStatus() == DIRECT && !force && !assets.isForcedJob(jobId)) return DIRECT;
            return null;
        });
        if (existing != null) return Map.of("status", existing.name());

        try {
            return Map.of("status", encode(jobId, source, force).name());
        } catch (Exception e) {
            String error = e instanceof FfmpegTranscodeEngine.Failure ? e.getMessage() : "无法处理源文件或发布 HLS";
            stateTransaction.executeWithoutResult(tx -> {
                assets.lock(enqueueLock(versionId));
                finish(asset(source), FAILED, List.of(), error);
            });
            throw new IOException(error);
        }
    }

    private TranscodeStatus encode(UUID jobId, Source source, boolean force) throws IOException {
        Files.createDirectories(tempRoot);
        Path input = Files.createTempFile(tempRoot, "stream-source-", ".tmp");
        List<String> profiles;
        try {
            try (var stream = files.openVersion(source.versionId())) {
                Files.copy(stream, input, StandardCopyOption.REPLACE_EXISTING);
            }
            var probe = engine.probe(input);
            boolean direct = !force && engine.isDirectPlayable(probe, source.filename());
            boolean needsEncoding = Boolean.TRUE.equals(stateTransaction.execute(tx -> {
                assets.lock(enqueueLock(source.versionId()));
                var asset = asset(source);
                asset.recordProbe(probe.videoCodec(), probe.audioCodec(), probe.width(), probe.height(), probe.durationMs());
                if (direct && !assets.isForcedJob(jobId)) {
                    finish(asset, DIRECT, List.of(), null);
                    return false;
                }
                asset.updateStatus(RUNNING, List.of(), null);
                return true;
            }));
            if (!needsEncoding) return DIRECT;

            Path destination = derived.transcodeDir(source.sha());
            Files.createDirectories(destination.getParent());
            Path staging = Files.createTempDirectory(destination.getParent(), ".hls-");
            try {
                profiles = engine.transcodeHls(input, staging, probe, segmentSeconds);
                if (!HlsFiles.validate(staging).equals(profiles)) throw new IOException("HLS 档位与清单不匹配");
                publish(staging, destination, source.sha(), profiles);
            } finally {
                FileSystemUtils.deleteRecursively(staging);
            }
        } finally {
            Files.deleteIfExists(input);
        }

        stateTransaction.executeWithoutResult(tx -> {
            assets.lock(enqueueLock(source.versionId()));
            finish(asset(source), READY, profiles, null);
        });
        return READY;
    }

    private void publish(Path staging, Path destination, String sha, List<String> profiles) throws IOException {
        // 不同版本可以共享内容哈希。每个哈希只发布一套完整 HLS 文件。
        try {
            stateTransaction.executeWithoutResult(tx -> {
                assets.lock(publicationLock(sha));
                try {
                    if (Files.exists(destination, NOFOLLOW_LINKS)) {
                        if (validPublication(destination, profiles)) return;
                        Path quarantine = Files.createTempDirectory(destination.getParent(), ".hls-invalid-");
                        try {
                            Files.move(destination, quarantine.resolve("bundle"), StandardCopyOption.ATOMIC_MOVE);
                            Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
                        } finally {
                            FileSystemUtils.deleteRecursively(quarantine);
                        }
                    } else {
                        Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static String publicationLock(String sha) {
        return "stream.transcode.publish:" + sha;
    }

    private static boolean validPublication(Path destination, List<String> profiles) {
        try {
            return Files.isDirectory(destination, NOFOLLOW_LINKS) && HlsFiles.validate(destination).equals(profiles);
        } catch (IOException e) {
            return false;
        }
    }

    private TranscodeAsset asset(Source source) {
        return assets.findByFileVersionId(source.versionId())
            .orElseGet(() -> assets.save(new TranscodeAsset(source.versionId(), source.nodeId(), source.sha())));
    }

    private void finish(TranscodeAsset asset, TranscodeStatus status, List<String> profiles, String error) {
        asset.updateStatus(status, profiles, error);
        audit.record(null, "STREAM_TRANSCODE_FINISH", "node", asset.getNodeId().toString(),
            Map.of("versionId", asset.getFileVersionId().toString(), "status", status.name(), "profiles", profiles));
    }

    private record Source(UUID nodeId, UUID versionId, String sha, String filename) {}
}
