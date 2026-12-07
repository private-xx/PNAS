package com.pnas.server.media;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.blobstore.DerivedStore;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.FileVersion;
import com.pnas.server.files.domain.Node;
import com.pnas.server.media.domain.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** 幂等入库:判定类型 → 提取元数据 → upsert media_assets(spec §5)。 */
@Service
public class MediaIngestService {

    public record IngestResult(UUID assetId, MediaKind kind, ThumbStatus thumbStatus) {}

    private final MediaAssetRepository assets;
    private final NodeRepository nodes;
    private final FileVersionRepository versions;
    private final FilesService files;
    private final DerivedStore derived;
    private final ExifReader exif;
    private final Mp4DurationReader mp4;
    private final boolean ffmpegThumbnailsEnabled;

    public MediaIngestService(MediaAssetRepository assets, NodeRepository nodes,
                              FileVersionRepository versions, FilesService files,
                              DerivedStore derived, ExifReader exif, Mp4DurationReader mp4,
                              PnasProperties properties) {
        this.assets = assets;
        this.nodes = nodes;
        this.versions = versions;
        this.files = files;
        this.derived = derived;
        this.exif = exif;
        this.mp4 = mp4;
        this.ffmpegThumbnailsEnabled = properties.stream().ffmpegThumbnailsEnabled();
    }

    @Transactional
    public Optional<IngestResult> ingest(UUID nodeId, UUID versionId) {
        Node node = nodes.findById(nodeId).orElseThrow(() -> new BusinessException(
            ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "节点不存在: " + nodeId));
        FileVersion version = versions.findById(versionId).orElseThrow(() -> new BusinessException(
            ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "文件版本不存在: " + versionId));
        // 防御错配 payload:版本必须属于该节点,否则资产会挂到错误的节点上
        if (!version.getNode().getId().equals(nodeId)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                "文件版本不属于该节点: " + versionId);
        }

        MediaKind kind = MediaTypes.classify(node.getName(), version.getMimeType());
        if (kind == null) {
            return Optional.empty();
        }
        ThumbStatus status = MediaTypes.canThumbnail(kind, node.getName(), ffmpegThumbnailsEnabled)
            ? ThumbStatus.PENDING
            : ThumbStatus.SKIPPED;

        Metadata md = kind == MediaKind.IMAGE ? readImage(versionId) : readVideo(versionId);
        // 无 EXIF 拍摄时间时优先使用源文件修改时间,其次使用版本创建时间。
        Instant fallback = version.getSourceMtime() != null ? version.getSourceMtime() : version.getCreatedAt();
        var takenAt = md.takenAt() != null ? md.takenAt() : fallback;
        var source = md.takenAt() != null ? TakenAtSource.EXIF : TakenAtSource.MTIME;

        MediaAsset asset = assets.findByFileVersionId(versionId).orElse(null);
        if (asset == null) {
            asset = assets.save(MediaAsset.create(versionId, nodeId, kind, takenAt, source,
                md.width(), md.height(), md.gpsLat(), md.gpsLon(), md.durationMs(), status));
        } else {
            asset.updateMetadata(takenAt, source, md.width(), md.height(), md.gpsLat(), md.gpsLon(),
                md.durationMs());
            // 整机恢复会还原 READY 元数据，重扫时需检查两个尺寸的派生文件是否齐备。
            String sha = version.getManifestSha256();
            if (asset.getThumbStatus() == ThumbStatus.READY) {
                if (!derived.exists(sha, 256) || !derived.exists(sha, 512)) {
                    asset.markThumb(status);
                }
            } else if (MediaTypes.canFfmpegThumbnail(kind, node.getName())) {
                // 重扫也可为 M3 已入库的媒体补封面，或在解码器更新后重试。
                asset.markThumb(status);
            }
            asset = assets.save(asset);
        }
        return Optional.of(new IngestResult(asset.getId(), kind, asset.getThumbStatus()));
    }

    /** 记录元数据的中间载体。 */
    private record Metadata(Instant takenAt, Integer width, Integer height,
                            Double gpsLat, Double gpsLon, Long durationMs) {}

    private Metadata readImage(UUID versionId) {
        try (InputStream in = files.openVersion(versionId)) {
            var data = exif.read(in);
            return new Metadata(data.takenAt(), data.width(), data.height(), data.gpsLat(),
                data.gpsLon(), null);
        } catch (IOException e) {
            throw new UncheckedIOException("读取图片内容失败", e);
        }
    }

    private Metadata readVideo(UUID versionId) {
        try (InputStream in = files.openVersion(versionId)) {
            return new Metadata(null, null, null, null, null, mp4.readDurationMs(in));
        } catch (IOException e) {
            throw new UncheckedIOException("读取视频内容失败", e);
        }
    }
}
