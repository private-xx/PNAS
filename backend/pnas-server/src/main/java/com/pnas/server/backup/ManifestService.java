package com.pnas.server.backup;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.backup.domain.Device;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 备份清单:每次调用按设备返回备份根下当前版本的相对路径、大小、源 mtime 与首末块哈希。
 *
 * <p>清单根 {@code /我的文件/<user>/自动备份/<deviceId>/} 在每次调用时幂等创建;
 * 条目按 relPath 升序,游标分页(limit 1..200)。</p>
 */
@Service
public class ManifestService {

    private static final String MANIFEST_SQL = """
        with recursive tree(id, kind, rel_path, visited) as (
            select n.id, n.kind, n.name, array[n.id]
            from nodes n
            where n.parent_id = :rootId and n.trashed_at is null
            union all
            select n.id, n.kind, tree.rel_path || '/' || n.name, tree.visited || n.id
            from tree
            join nodes n on n.parent_id = tree.id and n.trashed_at is null
            where tree.kind = 'DIR' and not (n.id = any(tree.visited))
        )
        select tree.rel_path, tree.id, fv.size_bytes, fv.source_mtime,
               fc.blob_hash as first_chunk_sha, lc.blob_hash as last_chunk_sha,
               fv.manifest_sha256, fv.version_no
        from tree
        join lateral (
            select fv.id, fv.size_bytes, fv.source_mtime, fv.manifest_sha256, fv.version_no
            from file_versions fv
            where fv.node_id = tree.id
            order by fv.version_no desc limit 1
        ) fv on true
        left join lateral (
            select vc.blob_hash from version_chunks vc
            where vc.version_id = fv.id
            order by vc.seq asc limit 1
        ) fc on true
        left join lateral (
            select vc.blob_hash from version_chunks vc
            where vc.version_id = fv.id
            order by vc.seq desc limit 1
        ) lc on true
        where tree.kind = 'FILE'
        """;

    public record Entry(String relPath, UUID nodeId, long size, Instant sourceMtime,
                        String firstChunkSha, String lastChunkSha, String manifestSha256,
                        int versionNo) {}

    public record Page(UUID rootNodeId, List<Entry> items, String nextCursor) {}

    private final DeviceRepository devices;
    private final FilesService files;
    private final NodeRepository nodes;
    private final EntityManager entityManager;
    private final MutationLock lock;

    public ManifestService(DeviceRepository devices, FilesService files, NodeRepository nodes,
                           EntityManager entityManager, MutationLock lock) {
        this.devices = devices;
        this.files = files;
        this.nodes = nodes;
        this.entityManager = entityManager;
        this.lock = lock;
    }

    @Transactional
    public Page page(SessionPrincipal me, UUID deviceId, String cursor, int limit) {
        Device device = devices.findByIdAndUserId(deviceId, me.userId())
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND,
                "设备不存在"));
        int cap = Math.min(Math.max(limit, 1), 200);

        Node home = files.homeOf(me);
        UUID ownerId = home.getOwner().getId();
        Node backup = ensureDir(home, ownerId, BackupPathPolicy.BACKUP_NAME);
        Node root = ensureDir(backup, ownerId, device.getId().toString());

        boolean hasCursor = cursor != null && !cursor.isBlank();
        String sql = MANIFEST_SQL
            + (hasCursor ? "and tree.rel_path collate \"C\" > :cursor\n" : "")
            + """
                order by tree.rel_path collate "C" asc
                limit :limitPlusOne
                """;
        var query = entityManager.createNativeQuery(sql)
            .setParameter("rootId", root.getId())
            .setParameter("limitPlusOne", cap + 1);
        if (hasCursor) {
            query.setParameter("cursor", cursor);
        }

        List<?> rows = query.getResultList();
        List<Entry> page = rows.subList(0, Math.min(rows.size(), cap)).stream()
            .map(row -> toEntry((Object[]) row))
            .toList();
        String next = rows.size() > cap ? page.get(cap - 1).relPath() : null;
        return new Page(root.getId(), page, next);
    }

    /**
     * 目录不存在则创建;重复调用返回既有目录(幂等)。
     *
     * <p>并发首建:先查(快路径),未命中时用 {@code insert ... on conflict do nothing}
     * 原子插入,再回读。两个请求同时首建时,后到者不会撞唯一索引报错。
     * 同名节点若为文件,一律 409(避免把文件当备份根,清单静默为空)。</p>
     */
    private Node ensureDir(Node parent, UUID ownerId, String name) {
        Node existing = nodes.findByParentIdAndNameAndTrashedAtIsNull(parent.getId(), name)
            .orElse(null);
        if (existing != null) {
            return requireDirectory(existing, name);
        }
        // 已有根不可移走或改名；只有首建需要加入树写锁，冲突时回读实际节点。
        lock.acquire();
        nodes.insertDirIfAbsent(parent.getId(), ownerId, name);
        Node created = nodes.findByParentIdAndNameAndTrashedAtIsNull(parent.getId(), name)
            .orElseThrow(() -> new IllegalStateException("无法创建备份目录: " + name));
        return requireDirectory(created, name);
    }

    private Node requireDirectory(Node node, String name) {
        if (node.getKind() != Node.Kind.DIR) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT,
                "备份目录路径被同名文件占用: " + name);
        }
        return node;
    }

    private static Entry toEntry(Object[] row) {
        Instant sourceMtime = switch (row[3]) {
            case null -> null;
            case Timestamp timestamp -> timestamp.toInstant();
            case OffsetDateTime dateTime -> dateTime.toInstant();
            case Instant instant -> instant;
            default -> throw new IllegalStateException("不支持的 source_mtime 类型: " + row[3].getClass());
        };
        return new Entry((String) row[0], (UUID) row[1], ((Number) row[2]).longValue(),
            sourceMtime, (String) row[4], (String) row[5], (String) row[6], ((Number) row[7]).intValue());
    }
}
