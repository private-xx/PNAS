package com.pnas.server.media;

import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.DerivedStore;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.common.error.ErrorCode;
import com.pnas.server.files.VersionService;
import com.pnas.server.job.JobService;
import com.pnas.server.media.domain.MediaAsset;
import com.pnas.server.media.domain.MediaKind;
import com.pnas.server.media.domain.ThumbStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** 媒体读取端点(spec §6);所有读取都经服务端 ACL,无权一律 404。 */
@RestController
@RequestMapping("/api/v1/media")
public class MediaController {

    private final MaintenanceLock maintenance;
    private final MediaTimelineService timeline;
    private final DerivedStore derived;
    private final VersionService versions;
    private final JobService jobs;

    public MediaController(MediaTimelineService timeline, DerivedStore derived, VersionService versions, JobService jobs,
                           MaintenanceLock maintenance) {
        this.maintenance = maintenance;
        this.timeline = timeline;
        this.versions = versions;
        this.derived = derived;
        this.jobs = jobs;
    }

    public record AssetDetail(UUID assetId, UUID nodeId, String name, String kind, java.time.Instant takenAt,
                              String takenAtSource, Integer width, Integer height, Long durationMs,
                              String thumbStatus, boolean hasGps, long sizeBytes) {}

    @GetMapping("/timeline")
    public List<MediaTimelineService.TimelineItem> timeline(
            @AuthenticationPrincipal SessionPrincipal me,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "60") int limit,
            @RequestParam(required = false) String kind) {
        return timeline.timeline(me, cursor, limit, parseKind(kind));
    }

    @GetMapping("/timeline/buckets")
    public List<MediaTimelineService.PeriodCount> buckets(
            @AuthenticationPrincipal SessionPrincipal me,
            @RequestParam(defaultValue = "0") int year,
            @RequestParam(required = false) String kind) {
        int y = year == 0 ? java.time.Year.now().getValue() : year;
        return timeline.buckets(me, y, parseKind(kind));
    }

    @GetMapping("/albums/dates")
    public List<MediaTimelineService.YearMonths> albumsDates(@AuthenticationPrincipal SessionPrincipal me) {
        return timeline.albumsDates(me);
    }

    @GetMapping("/assets/{id}")
    public AssetDetail detail(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        var current = timeline.readable(me, id);
        MediaAsset asset = current.asset();
        return new AssetDetail(asset.getId(), asset.getNodeId(), current.name(), asset.getKind().name(),
            asset.getTakenAt(), asset.getTakenAtSource().name(), asset.getWidth(), asset.getHeight(),
            asset.getDurationMs(), asset.getThumbStatus().name(), asset.getGpsLat() != null,
            current.version().getSizeBytes());
    }

    @GetMapping("/assets/{id}/thumb")
    public ResponseEntity<byte[]> thumb(@AuthenticationPrincipal SessionPrincipal me,
                                        @PathVariable UUID id,
                                        @RequestParam(defaultValue = "256") int size,
                                        @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        if (size != 256 && size != 512) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                "仅支持 256 或 512 缩略图");
        }
        var current = timeline.readable(me, id);
        if (current.asset().getThumbStatus() != ThumbStatus.READY) {
            throw new BusinessException(ErrorCode.THUMB_UNSUPPORTED, HttpStatus.NOT_FOUND,
                "该媒体暂无可用缩略图");
        }
        String sha = current.version().getManifestSha256();
        String etag = "\"" + sha + "-" + size + "\"";
        if (etag.equals(ifNoneMatch)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(etag).build();
        }
        try (var lease = maintenance.shared(); InputStream in = derived.open(sha, size)) {
            return ResponseEntity.ok()
                .eTag(etag)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=604800")
                .contentType(MediaType.IMAGE_JPEG)
                .body(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException("读取缩略图失败", e);
        }
    }

    @GetMapping("/assets/{id}/content")
    public ResponseEntity<StreamingResponseBody> content(
            @AuthenticationPrincipal SessionPrincipal me,
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {
        var current = timeline.readable(me, id);
        var download = versions.downloadCurrent(me, current.asset().getNodeId(), current.version().getId(), rangeHeader);
        var spec = download.range();
        StreamingResponseBody body = out -> {
            try (InputStream in = download.stream()) {
                in.transferTo(out);
            }
        };
        var builder = ResponseEntity.status(spec.ranged() ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK)
            .contentLength(spec.length())
            .header(HttpHeaders.ACCEPT_RANGES, "bytes")
            .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
            .contentType(contentTypeOf(current));
        if (spec.ranged()) {
            builder.header(HttpHeaders.CONTENT_RANGE,
                "bytes " + spec.start() + "-" + (spec.start() + spec.length() - 1) + "/" + download.totalSize());
        }
        return builder.body(body);
    }

    @PostMapping("/reindex")
    public ResponseEntity<Map<String, Object>> reindex(@AuthenticationPrincipal SessionPrincipal me) {
        if (!me.isAdmin()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "仅管理员可重建媒体索引");
        }
        UUID jobId = jobs.enqueue("media.reindex", Map.of(), 1, 0);
        return ResponseEntity.accepted().body(Map.of("jobId", jobId.toString()));
    }

    /**
     * 内容类型:优先版本 MIME;上传链路历史上固定写 {@code application/octet-stream},
     * 此时按文件名推断(保证图片与 {@code <video>} 能直放/在线播放);最后回退 octet-stream。
     */
    private MediaType contentTypeOf(MediaTimelineService.Readable current) {
        String mime = current.version().getMimeType();
        if (mime != null && !mime.isBlank()) {
            try {
                MediaType parsed = MediaType.parseMediaType(mime.trim());
                if (!MediaType.APPLICATION_OCTET_STREAM.equals(parsed)) {
                    return parsed;
                }
            } catch (IllegalArgumentException ignored) {
                // 版本里的 MIME 非法:继续按文件名推断
            }
        }
        return MediaTypeFactory.getMediaType(current.name())
            .orElse(MediaType.APPLICATION_OCTET_STREAM);
    }

    /** kind 参数容错:缺省为空;大小写不敏感;非法值映射为统一 400 错误体而非 500。 */
    private static MediaKind parseKind(String kind) {
        if (kind == null || kind.isBlank()) {
            return null;
        }
        try {
            return MediaKind.valueOf(kind.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                "kind 仅支持 IMAGE 或 VIDEO");
        }
    }
}
