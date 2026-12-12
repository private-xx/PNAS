package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.Node;
import com.pnas.server.files.domain.UploadSession;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.User;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 分块上传:先落块(blobstore 校验+去重),后提交元数据(版本化写入,绝不静默覆盖)。
 * 语义见架构 v0.3 §6.3 与需求 FR-FS-02/04。
 */
@Service
public class UploadService {

    private final MaintenanceLock maintenance;
    private final UploadSessionRepository sessions;
    private final NodeRepository nodes;
    private final FileVersionRepository versions;
    private final VersionWriter writer;
    private final FileEvents events;
    private final BlobStore blobs;
    private final NodeAccess access;
    private final MutationLock lock;
    private final UserRepository users;
    private final AuditService audit;
    private final TransactionTemplate shortTx;
    private final int chunkSize;
    private final Clock clock;

    public UploadService(UploadSessionRepository sessions, NodeRepository nodes,
                         FileVersionRepository versions, VersionWriter writer, FileEvents events,
                         BlobStore blobs, NodeAccess access, MutationLock lock, UserRepository users,
                         AuditService audit, PlatformTransactionManager txManager, PnasProperties props,
                         MaintenanceLock maintenance, Clock clock) {
        this.clock = clock;
        this.maintenance = maintenance;
        this.sessions = sessions;
        this.nodes = nodes;
        this.versions = versions;
        this.writer = writer;
        this.events = events;
        this.blobs = blobs;
        this.access = access;
        this.lock = lock;
        this.users = users;
        this.audit = audit;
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
        sessions.lockDestination(destParentId, NodeNames.validate(filename));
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
        s.setLastActivityAt(clock.instant());
        s.setReceivedChunks(new ArrayList<>());
        s.setChunkHashes(new HashMap<>());
        s.setChunkSizes(new HashMap<>());
        return sessions.save(s).getId();
    }

    /** 预检和登记使用独立快照；网络接收、哈希校验及去重期间不占事务或树锁。 */
    @Transactional(propagation = Propagation.NEVER)
    public void acceptChunk(UUID actorId, UUID uploadId, int seq, InputStream body, String sha256) {
        try (var lease = maintenance.shared()) {
            long expected = shortTx.execute(status -> {
                UploadSession s = lockOwned(uploadId, actorId);
                requireOpen(s);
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
                UploadSession s = lockOwned(uploadId, actorId);
                requireOpen(s);
                requireWriteOnDest(s);
                if (!s.getReceivedChunks().contains(seq)) s.getReceivedChunks().add(seq);
                s.getChunkHashes().put(seq, sha256);
                s.getChunkSizes().put(seq, expected);
                s.setLastActivityAt(clock.instant());
            });
        }
    }

    @Transactional
    public Completed complete(UUID actorId, UUID uploadId) {
        maintenance.sharedUntilCompletion();
        UploadSession s = lockOwned(uploadId, actorId);
        if ("COMPLETE".equals(s.getState())) return completedResult(s);
        requireOpen(s);
        Node existing = requireWriteOnDest(s);
        if (existing != null && existing.getKind() != Node.Kind.FILE) {
            throw new BusinessException(ErrorCode.NAME_CONFLICT, HttpStatus.CONFLICT, "同名目录已存在，不能作为文件写入");
        }
        var data = uploadData(s);
        boolean dedup = versions.existsByManifestSha256(data.manifestSha256());
        Node dir = s.getDestParent();
        Node file = existing != null ? existing : nodes.save(Node.file(dir.getOwner(), dir, s.getFilename()));
        var version = writer.append(file, s.getUser(), data);
        s.setCompletedNodeId(file.getId());
        s.setCompletedVersionId(version.getId());
        s.setCompletedDedup(dedup);
        s.setState("COMPLETE");
        audit.record(actorId, "UPLOAD_COMPLETE", "NODE", file.getId().toString(),
            Map.of("filename", s.getFilename(), "versionNo", version.getVersionNo(), "sizeBytes", version.getSizeBytes()));
        events.afterCommit(Set.of(version.getId()), Set.of());
        return new Completed(file.getId(), version.getVersionNo(), version.getSizeBytes(), dedup);
    }

    private Completed completedResult(UploadSession s) {
        var me = principal(s.getUser());
        UUID nodeId = s.getCompletedNodeId();
        if (nodeId == null || s.getCompletedVersionId() == null || s.getCompletedDedup() == null) {
            throw resultUnavailable();
        }
        var version = versions.findById(s.getCompletedVersionId())
            .filter(v -> nodeId.equals(v.getNode().getId())).orElseThrow(this::resultUnavailable);
        var chain = access.activeChain(nodeId);
        if (chain.size() < 2 || chain.getFirst().getKind() != Node.Kind.FILE) throw resultUnavailable();
        access.require(me, chain.get(1).getId(), "UPLOAD");
        access.require(me, nodeId, "OVERWRITE");
        return new Completed(nodeId, version.getVersionNo(), version.getSizeBytes(), s.getCompletedDedup());
    }

    private BusinessException resultUnavailable() {
        return new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "上传已完成，原提交结果不可用");
    }

    private VersionWriter.Data uploadData(UploadSession s) {
        int count = chunkCount(s);
        if (s.getReceivedChunks().size() != count) {
            throw new BusinessException(ErrorCode.CHUNK_MISSING, HttpStatus.BAD_REQUEST,
                "分块不完整: 已收 " + s.getReceivedChunks().size() + "/" + count);
        }
        var manifest = new StringBuilder();
        var parts = new ArrayList<VersionWriter.Part>(count);
        for (int i = 0; i < count; i++) {
            String hash = s.getChunkHashes().get(i);
            Long size = s.getChunkSizes().get(i);
            if (hash == null || size == null) {
                throw new BusinessException(ErrorCode.CHUNK_MISSING, HttpStatus.BAD_REQUEST, "缺少第 " + i + " 块的记录");
            }
            manifest.append(hash);
            parts.add(new VersionWriter.Part(i, hash, size));
        }
        String sha256 = Sha256.hex(manifest.toString().getBytes(StandardCharsets.UTF_8));
        return new VersionWriter.Data(s.getTotalSize(), "application/octet-stream", sha256, s.getSourceMtime(), parts);
    }

    @Transactional
    public void cancel(UUID actorId, UUID uploadId) {
        UploadSession s = lockOwned(uploadId, actorId);
        requireOpen(s);
        s.setState("CANCELLED");
    }

    /** 树锁稳定锁范围；先按 UUID 锁节点，最后锁会话。状态和授权由调用方基于锁后的实体复查。 */
    private UploadSession lockOwned(UUID uploadId, UUID actorId) {
        lock.acquire();
        sessions.lockHint(uploadId, actorId).ifPresent(hint -> {
            if ("OPEN".equals(hint.getState())) {
                sessions.lockDestination(hint.getParentId(), hint.getFilename());
            } else if ("COMPLETE".equals(hint.getState()) && hint.getCompletedNodeId() != null) {
                sessions.lockResult(hint.getCompletedNodeId());
            }
        });
        UploadSession s = sessions.findByIdForUpdate(uploadId)
            .orElseThrow(() -> new BusinessException(ErrorCode.UPLOAD_SESSION_INVALID,
                HttpStatus.BAD_REQUEST, "上传会话不存在"));
        if (!s.getUser().getId().equals(actorId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN,
                "上传会话不属于当前用户");
        }
        return s;
    }

    private void requireOpen(UploadSession s) {
        if (!"OPEN".equals(s.getState())) {
            throw new BusinessException(ErrorCode.UPLOAD_SESSION_INVALID,
                HttpStatus.BAD_REQUEST, "上传会话不在 OPEN 状态");
        }
    }

    private SessionPrincipal principal(User actor) {
        if (actor.getStatus() != User.Status.ACTIVE) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "账号已停用");
        }
        return new SessionPrincipal(actor.getId(), actor.getUsername(), actor.getRole(), null);
    }

    /** 仅 OPEN 阶段按名称复核目标，不能只在开始时判断是否为覆盖。 */
    private Node requireWriteOnDest(UploadSession s) {
        var me = principal(s.getUser());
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
