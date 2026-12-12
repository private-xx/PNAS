package com.pnas.server.files;

import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.files.domain.FileVersion;
import com.pnas.server.files.domain.Node;
import com.pnas.server.files.domain.VersionChunk;
import com.pnas.server.iam.domain.User;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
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

    private final MaintenanceLock maintenance;
    private final FileVersionRepository versions;
    private final VersionChunkRepository chunks;

    public VersionWriter(FileVersionRepository versions, VersionChunkRepository chunks, MaintenanceLock maintenance) {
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

    @Transactional(propagation = Propagation.MANDATORY)
    public FileVersion append(Node file, User actor, Data data) {
        maintenance.sharedUntilCompletion();
        if (file.getKind() != Node.Kind.FILE) throw new IllegalArgumentException("只能为文件追加版本");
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
