package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.backup.BackupPathPolicy;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.User;
import com.pnas.server.job.MaintenanceExecution;
import com.pnas.server.job.domain.Job;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TrashPurgeService {
    private enum Mode { MANUAL, EXPIRE, PREVIEW }

    enum Outcome {
        CANDIDATE, DELETED, STALE_BATCH, PROTECTED_PATH, MIXED_OWNER, OPEN_UPLOAD, LIBRARY_ROOT,
        DISABLED, NOT_EXPIRED, NESTED_NOT_EXPIRED, TREE_CHANGED
    }

    private final MutationLock lock;
    private final MaintenanceExecution execution;
    private final NodeRepository nodes;
    private final UserRepository users;
    private final BackupPathPolicy backups;
    private final UploadSessionRepository uploads;
    private final StoragePolicyService policies;
    private final Clock clock;
    private final JdbcTemplate jdbc;
    private final AuditService audit;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void purge(UUID id, Instant trashedAt, UUID actorId) {
        Outcome result = process(id, trashedAt, actorId, Mode.MANUAL, null, null);
        if (result != Outcome.DELETED) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "删除批次已变更或该项受保护");
        }
    }

    /** 一个任务可跨多次策略更新。每棵树独立提交，预览走相同校验但不写元数据。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Outcome expire(Job job, NodeRepository.TrashBatch batch, UUID actor, boolean preview, Integer trial) {
        if (!TrashExpiryHandler.TYPE.equals(job.getType())) throw new IllegalStateException("非过期任务");
        return process(batch.getId(), batch.getTrashedAt(), actor, preview ? Mode.PREVIEW : Mode.EXPIRE, trial, job);
    }

    private Outcome process(UUID id, Instant batch, UUID actor, Mode mode, Integer trial, Job job) {
        lock.acquire();
        if (mode != Mode.MANUAL) execution.require(job);
        Node root = nodes.findByIdForUpdate(id).orElse(null);
        if (root == null) {
            if (mode != Mode.MANUAL) return Outcome.STALE_BATCH;
            throw new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "节点不存在");
        }
        UUID owner = root.getOwner().getId();
        if (mode == Mode.MANUAL) requireOwnerOrAdmin(actor, owner);
        if (batch == null || !batch.equals(root.getTrashedAt())) return Outcome.STALE_BATCH;
        var chain = nodes.findAncestorChain(id);
        if (chain.size() < 2 || chain.getLast().getParent() != null || backups.classify(chain).protectedRoot()) {
            return Outcome.PROTECTED_PATH;
        }
        if (chain.stream().skip(1).anyMatch(n -> n.getTrashedAt() != null || n.getKind() != Node.Kind.DIR)) {
            return Outcome.PROTECTED_PATH;
        }
        if (chain.stream().anyMatch(n -> !owner.equals(n.getOwner().getId()))) return Outcome.MIXED_OWNER;

        Instant cutoff = null;
        if (mode != Mode.MANUAL) {
            var policy = policies.get();
            if (mode == Mode.EXPIRE && !policy.trashEnabled()) return Outcome.DISABLED;
            int days = mode == Mode.PREVIEW && trial != null ? trial : policy.retentionDays();
            cutoff = clock.instant().minus(days, ChronoUnit.DAYS);
            if (batch.isAfter(cutoff)) return Outcome.NOT_EXPIRED;
        }

        var locked = new HashSet<>(nodes.lockTrashTree(id));
        var tree = nodes.trashTreeLeavesFirst(id);
        if (tree.size() != locked.size() || tree.isEmpty()) return Outcome.TREE_CHANGED;
        for (Node node : tree) {
            if (!locked.contains(node.getId())) return Outcome.TREE_CHANGED;
            if (!owner.equals(node.getOwner().getId())) return Outcome.MIXED_OWNER;
            if (cutoff != null && node.getTrashedAt() != null && node.getTrashedAt().isAfter(cutoff)) {
                return Outcome.NESTED_NOT_EXPIRED;
            }
        }
        if (nodes.containsLibraryRoot(id)) return Outcome.LIBRARY_ROOT;
        if (uploads.lockTreeSessions(id).stream().anyMatch(s -> !"COMPLETE".equals(s) && !"CANCELLED".equals(s))) {
            return Outcome.OPEN_UPLOAD;
        }
        if (mode == Mode.PREVIEW) return Outcome.CANDIDATE;

        if (mode == Mode.EXPIRE) execution.require(job);
        deleteTree(id, tree);
        audit.record(actor, "NODE_PURGE", "NODE", id.toString(),
            Map.of("expiredOnly", mode == Mode.EXPIRE, "trashedAt", batch.toString(), "nodes", tree.size()));
        if (mode == Mode.EXPIRE) execution.require(job);
        return Outcome.DELETED;
    }

    private void deleteTree(UUID id, List<Node> tree) {
        uploads.deleteTerminalTreeSessions(id);
        // 自引用外键为 SET NULL；只删叶子，任何未预见的子项都使整树回滚。
        int[][] counts = jdbc.batchUpdate("""
            delete from nodes n where n.id=? and not exists (select 1 from nodes c where c.parent_id=n.id)
            """, tree, 256, (ps, node) -> ps.setObject(1, node.getId()));
        for (int[] group : counts) {
            for (int count : group) {
                if (count != 1) throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "回收树已变更");
            }
        }
    }

    private void requireOwnerOrAdmin(UUID actor, UUID owner) {
        if (actor == null || users.findById(actor).filter(u -> u.getStatus() == User.Status.ACTIVE
                && (owner.equals(actor) || u.getRole() == User.Role.ADMIN)).isEmpty()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "无权永久删除该节点");
        }
    }
}
