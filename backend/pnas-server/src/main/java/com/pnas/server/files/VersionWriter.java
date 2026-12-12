package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.FileVersion;
import com.pnas.server.files.domain.Node;
import com.pnas.server.files.domain.VersionChunk;
import com.pnas.server.iam.domain.User;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

/** 上传、复制和回滚共用的版本写入；调用方按维护、树、目标节点的顺序加锁，负责授权、审计和事件。 */
@Service
public class VersionWriter {
    public record Part(int seq, String blobHash, long sizeBytes) {}
    public record Data(long sizeBytes, String mimeType, String manifestSha256, Instant sourceMtime, List<Part> parts) {
        public Data {
            parts = List.copyOf(parts);
        }
    }

    private final BlobStore blobs;
    private final MaintenanceLock maintenance;
    private final FileVersionRepository versions;
    private final VersionChunkRepository chunks;

    public VersionWriter(FileVersionRepository versions, VersionChunkRepository chunks,
                         MaintenanceLock maintenance, BlobStore blobs) {
        this.blobs = blobs;
        this.maintenance = maintenance;
        this.versions = versions;
        this.chunks = chunks;
    }

    @Transactional(readOnly = true)
    public Data from(FileVersion version) {
        maintenance.sharedUntilCompletion();
        var parts = chunks.findAllByVersionIdOrderBySeqAsc(version.getId()).stream()
            .map(c -> new Part(c.getSeq(), c.getBlobHash(), c.getSizeBytes())).toList();
        return new Data(version.getSizeBytes(), version.getMimeType(), version.getManifestSha256(),
            version.getSourceMtime(), parts);
    }

    /** 发布只核对清单和磁盘元数据；内容重算仍由巡检负责。 */
    private void verify(Data data) {
        long remaining = data.sizeBytes();
        var digest = Sha256.newDigest();
        int seq = 0;
        for (var part : data.parts()) {
            if (part.seq() != seq++ || part.sizeBytes() <= 0 || part.sizeBytes() > remaining) {
                throw invalidManifest();
            }
            try {
                blobs.verifySize(part.blobHash(), part.sizeBytes());
            } catch (IOException e) {
                throw new BusinessException(ErrorCode.CHUNK_INVALID, HttpStatus.BAD_REQUEST,
                    "分块缺失或长度异常，请重新上传");
            }
            remaining -= part.sizeBytes();
            digest.update(part.blobHash().getBytes(StandardCharsets.US_ASCII));
        }
        if (remaining != 0 || !HexFormat.of().formatHex(digest.digest()).equals(data.manifestSha256())) {
            throw invalidManifest();
        }
    }

    private BusinessException invalidManifest() {
        return new BusinessException(ErrorCode.CHUNK_INVALID, HttpStatus.BAD_REQUEST, "版本清单不一致");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public FileVersion append(Node file, User actor, Data data) {
        maintenance.sharedUntilCompletion();
        if (file.getKind() != Node.Kind.FILE) throw new IllegalArgumentException("只能为文件追加版本");
        verify(data);
        int next = versions.findTopByNodeIdOrderByVersionNoDesc(file.getId())
            .map(v -> v.getVersionNo() + 1).orElse(1);
        var version = new FileVersion();
        version.setNode(file);
        version.setVersionNo(next);
        version.setCreatedBy(actor);
        version.setSizeBytes(data.sizeBytes());
        version.setMimeType(data.mimeType());
        version.setManifestSha256(data.manifestSha256());
        version.setSourceMtime(data.sourceMtime());
        versions.save(version);

        chunks.saveAll(data.parts().stream().map(part -> {
            var row = new VersionChunk();
            row.setVersion(version);
            row.setSeq(part.seq());
            row.setBlobHash(part.blobHash());
            row.setSizeBytes(part.sizeBytes());
            return row;
        }).toList());
        file.setSizeBytes(data.sizeBytes());
        return version;
    }
}
