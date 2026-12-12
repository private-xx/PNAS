package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.FileVersion;
import com.pnas.server.files.domain.Node;
import com.pnas.server.files.domain.UploadSession;
import com.pnas.server.files.domain.VersionChunk;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.User;
import com.pnas.server.job.JobService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 分块上传:先落块(blobstore 校验+去重),后提交元数据(版本化写入,绝不静默覆盖)。
 * 语义见架构 v0.3 §6.3 与需求 FR-FS-02/04。
 */
@Service
public class UploadService {

    private static final Logger log = LoggerFactory.getLogger(UploadService.class);

    private final UploadSessionRepository sessions;
    private final NodeRepository nodes;
    private final FileVersionRepository versions;
    private final VersionChunkRepository chunks;
    private final BlobStore blobs;
    private final NodeAccess access;
    private final MutationLock lock;
    private final UserRepository users;
    private final AuditService audit;
    private final ObjectProvider<JobService> jobs;
    /** afterCommit 阶段原事务资源仍绑定,入队必须显式开新事务,否则写入会"参与"已提交事务而丢失(R18)。 */
    private final TransactionTemplate shortTx;
    private final int chunkSize;

    public UploadService(UploadSessionRepository sessions, NodeRepository nodes,
                         FileVersionRepository versions, VersionChunkRepository chunks,
                         BlobStore blobs, NodeAccess access, MutationLock lock, UserRepository users,
                         AuditService audit, ObjectProvider<JobService> jobs,
                         PlatformTransactionManager txManager, PnasProperties props) {
        this.sessions = sessions;
        this.nodes = nodes;
        this.versions = versions;
        this.chunks = chunks;
        this.blobs = blobs;
        this.access = access;
        this.lock = lock;
        this.users = users;
        this.audit = audit;
        this.jobs = jobs;
        this.shortTx = new TransactionTemplate(txManager);
        this.shortTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.chunkSize = props.upload().chunkSize();
    }

    public record Completed(UUID nodeId, int versionNo, long size, boolean dedup) {}

    @Transactional
    public UUID start(User actor, UUID destParentId, String filename, long totalSize) {
        return start(actor.getId(), destParentId, filename, totalSize, null);
    }

    @Transactional
    public UUID start(User actor, UUID destParentId, String filename, long totalSize, Instant sourceMtime) {
        return start(actor.getId(), destParentId, filename, totalSize, sourceMtime);
    }

    @Transactional
    public UUID start(UUID actorId, UUID destParentId, String filename, long totalSize, Instant sourceMtime) {
        if (destParentId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "缺少目标目录");
        }
        if (totalSize < 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                "文件大小不能为负: " + totalSize);
        }
        lock.acquire();
        User actor = users.findById(actorId).orElseThrow(() -> new BusinessException(
            ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "用户不存在"));
        var s = new UploadSession();
        s.setUser(actor);
        s.setDestParent(nodes.getReferenceById(destParentId));
        s.setFilename(filename);
        requireWriteOnDest(s);
        s.setTotalSize(totalSize);
        s.setSourceMtime(sourceMtime);
        s.setChunkSize(chunkSize);
        s.setState("OPEN");
        s.setReceivedChunks(new ArrayList<>());
        s.setChunkHashes(new HashMap<>());
        s.setChunkSizes(new HashMap<>());
        return sessions.save(s).getId();
    }

    /** 预检和登记使用独立快照；网络接收、哈希校验及去重期间不占事务或树锁。 */
    @Transactional(propagation = Propagation.NEVER)
    public void acceptChunk(UUID actorId, UUID uploadId, int seq, InputStream body, String sha256) {
        long expected = shortTx.execute(status -> {
            UploadSession s = requireOpenFor(uploadId, actorId);
            requireWriteOnDest(s);
            if (chunkCount(s) == 0) {
                throw new BusinessException(ErrorCode.CHUNK_INVALID, HttpStatus.BAD_REQUEST, "空文件无需上传分块");
            }
            return expectedChunkSize(s, seq);
        });
        try {
            blobs.store(body, expected, sha256);
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.CHUNK_INVALID, HttpStatus.BAD_REQUEST, "分块校验失败");
        }
        shortTx.executeWithoutResult(status -> {
            lock.acquire();
            UploadSession s = requireOwnedForUpdate(uploadId, actorId);
            requireOpen(s);
            requireWriteOnDest(s);
            if (!s.getReceivedChunks().contains(seq)) s.getReceivedChunks().add(seq);
            s.getChunkHashes().put(seq, sha256);
            s.getChunkSizes().put(seq, expected);
        });
    }

    @Transactional
    public Completed complete(UUID actorId, UUID uploadId) {
        lock.acquire();
        UploadSession s = requireOwnedForUpdate(uploadId, actorId);
        Node existing = requireWriteOnDest(s);
        if (existing != null && existing.getKind() != Node.Kind.FILE) {
            throw new BusinessException(ErrorCode.NAME_CONFLICT, HttpStatus.CONFLICT, "同名目录已存在，不能作为文件写入");
        }
        if ("COMPLETE".equals(s.getState())) {
            if (existing == null) {
                throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "会话已完成但目标文件已被移动或改名");
            }
            int existingVer = versions.findTopByNodeIdOrderByVersionNoDesc(existing.getId())
                .map(FileVersion::getVersionNo).orElse(0);
            return new Completed(existing.getId(), existingVer, s.getTotalSize(), true);
        }
        requireOpen(s);
        int count = chunkCount(s);
        if (s.getReceivedChunks().size() != count) {
            throw new BusinessException(ErrorCode.CHUNK_MISSING, HttpStatus.BAD_REQUEST,
                "分块不完整: 已收 " + s.getReceivedChunks().size() + "/" + count);
        }
        for (int i = 0; i < count; i++) {
            if (s.getChunkHashes().get(i) == null) {
                throw new BusinessException(ErrorCode.CHUNK_MISSING, HttpStatus.BAD_REQUEST,
                    "缺少第 " + i + " 块的哈希记录");
            }
        }
        var user = s.getUser();
        Node dir = s.getDestParent();
        // 同目录同名文件 → 新增版本;否则创建 FILE 节点(版本化写入,FR-FS-04)
        Node file = existing != null ? existing : nodes.save(Node.file(dir.getOwner(), dir, s.getFilename()));
        int nextVer = versions.findTopByNodeIdOrderByVersionNoDesc(file.getId())
            .map(v -> v.getVersionNo() + 1).orElse(1);

        var manifest = new StringBuilder();
        for (int i = 0; i < count; i++) {
            manifest.append(s.getChunkHashes().get(i));
        }

        String manifestHex = Sha256.hex(manifest.toString().getBytes(StandardCharsets.UTF_8));
        // 去重语义:该内容的版本此前已存在于仓库(秒传命中)
        boolean dedup = versions.existsByManifestSha256(manifestHex);

        var fv = new FileVersion();
        fv.setNode(file);
        fv.setVersionNo(nextVer);
        fv.setSizeBytes(s.getTotalSize());
        fv.setMimeType("application/octet-stream");
        fv.setCreatedBy(user);
        fv.setManifestSha256(manifestHex);
        fv.setSourceMtime(s.getSourceMtime());
        versions.save(fv);

        List<VersionChunk> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var c = new VersionChunk();
            c.setVersion(fv);
            c.setSeq(i);
            c.setBlobHash(s.getChunkHashes().get(i));
            c.setSizeBytes(s.getChunkSizes().getOrDefault(i, 0L));
            rows.add(c);
        }
        chunks.saveAll(rows);

        file.setSizeBytes(s.getTotalSize());
        s.setState("COMPLETE");
        audit.record(actorId, "UPLOAD_COMPLETE", "NODE", file.getId().toString(),
            Map.of("filename", s.getFilename(), "versionNo", nextVer, "sizeBytes", s.getTotalSize()));
        // 正常提交路径才触发扫描;幂等分支(会话已 COMPLETE)不重复入队
        enqueueMediaScanAfterCommit(file.getId(), fv.getId());
        return new Completed(file.getId(), nextVer, s.getTotalSize(), dedup);
    }

    @Transactional
    public void cancel(UUID actorId, UUID uploadId) {
        UploadSession s = requireOpenFor(uploadId, actorId);
        s.setState("CANCELLED");
    }

    /**
     * R18:入队必须在**提交之后**执行,否则 (a) 入队抛异常会污染上传事务(rollback-only),
     * (b) 调度器可能在本事务提交前领到 media.scan,读不到刚写入的版本行。
     * 无活动事务同步时(理论上不会发生)退化为立即入队。
     */
    private void enqueueMediaScanAfterCommit(UUID nodeId, UUID versionId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    // 必须 REQUIRES_NEW:afterCommit 时原事务资源仍绑定,默认传播会加入已提交事务导致丢写
                    try {
                        shortTx.executeWithoutResult(status -> enqueueMediaScan(nodeId, versionId));
                    } catch (Exception e) {
                        log.warn("提交后入队 media.scan 失败,nodeId={} versionId={}", nodeId, versionId, e);
                    }
                }
            });
        } else {
            enqueueMediaScan(nodeId, versionId);
        }
    }

    /** 上传完成后入队媒体扫描;入队失败只告警,绝不让上传失败(可用 media.reindex 兜底)。 */
    private void enqueueMediaScan(UUID nodeId, UUID versionId) {
        try {
            jobs.getObject().enqueue("media.scan", Map.of(
                "nodeId", nodeId.toString(),
                "versionId", versionId.toString()), 10, 0);
        } catch (Exception e) {
            log.warn("入队 media.scan 失败,nodeId={} versionId={}", nodeId, versionId, e);
        }
    }

    /** 会话必须属于该主体;**加行锁**,用于 complete 的幂等与并发串行化。 */
    private UploadSession requireOwnedForUpdate(UUID uploadId, UUID actorId) {
        UploadSession s = sessions.findByIdForUpdate(uploadId)
            .orElseThrow(() -> new BusinessException(ErrorCode.UPLOAD_SESSION_INVALID,
                HttpStatus.BAD_REQUEST, "上传会话不存在"));
        if (!s.getUser().getId().equals(actorId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN,
                "上传会话不属于当前用户");
        }
        return s;
    }

    /** 会话必须属于该主体(不限状态,供幂等探测使用)。 */
    private UploadSession requireOwned(UUID uploadId, UUID actorId) {
        UploadSession s = sessions.findById(uploadId)
            .orElseThrow(() -> new BusinessException(ErrorCode.UPLOAD_SESSION_INVALID,
                HttpStatus.BAD_REQUEST, "上传会话不存在"));
        if (!s.getUser().getId().equals(actorId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN,
                "上传会话不属于当前用户");
        }
        return s;
    }

    /** 会话必须是 OPEN 且属于该主体(操作上传的其他端点用)。 */
    private UploadSession requireOpenFor(UUID uploadId, UUID actorId) {
        UploadSession s = requireOwned(uploadId, actorId);
        requireOpen(s);
        return s;
    }

    private void requireOpen(UploadSession s) {
        if (!"OPEN".equals(s.getState())) {
            throw new BusinessException(ErrorCode.UPLOAD_SESSION_INVALID,
                HttpStatus.BAD_REQUEST, "上传会话不在 OPEN 状态");
        }
    }

    /** 各阶段均重新解析同名目标，不能只在开始时判断是否为覆盖。 */
    private Node requireWriteOnDest(UploadSession s) {
        User actor = s.getUser();
        if (actor.getStatus() != User.Status.ACTIVE) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "账号已停用");
        }
        var me = new SessionPrincipal(actor.getId(), actor.getUsername(), actor.getRole(), null);
        Node dir = access.require(me, s.getDestParent().getId(), "UPLOAD");
        String name = NodeNames.validate(s.getFilename());
        access.requireDestination(me, dir, name);
        Node existing = nodes.findByParentIdAndNameAndTrashedAtIsNull(dir.getId(), name)
            .orElse(null);
        if (existing != null && existing.getKind() == Node.Kind.FILE) {
            access.require(me, existing.getId(), "OVERWRITE");
        }
        return existing;
    }

    private int chunkCount(UploadSession s) {
        if (s.getTotalSize() <= 0) return 0; // 空文件:0 块,complete 直接建 0 块版本
        return (int) ((s.getTotalSize() + chunkSize - 1) / chunkSize);
    }

    private long expectedChunkSize(UploadSession s, int seq) {
        int count = chunkCount(s);
        if (seq < 0 || seq >= count) {
            throw new BusinessException(ErrorCode.CHUNK_INVALID,
                HttpStatus.BAD_REQUEST, "分块序号越界: " + seq);
        }
        if (seq == count - 1) {
            long remainder = s.getTotalSize() - (long) chunkSize * (count - 1);
            return remainder > 0 ? remainder : chunkSize;
        }
        return chunkSize;
    }
}
