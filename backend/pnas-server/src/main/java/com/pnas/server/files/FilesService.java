package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.FileVersion;
import com.pnas.server.files.domain.Node;
import com.pnas.server.files.domain.VersionChunk;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.ShareService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.User;
import com.pnas.server.stream.LibraryRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 节点树与文件内容编排。所有对外操作都在**服务端**先做 ACL 判定(FR-AUTH-06 / NFR-SEC-03)。
 */
@Service
public class FilesService {

    private final NodeRepository nodes;
    private final FileVersionRepository versions;
    private final VersionChunkRepository chunks;
    private final BlobStore blobs;
    private final AclService acl;
    private final UserRepository users;
    private final AuditService audit;
    private final MutationLock lock;
    private final NodeAccess access;
    private final ShareService shares;
    private final LibraryRepository libraries;
    private final FileEvents events;

    public FilesService(NodeRepository nodes, FileVersionRepository versions,
                        VersionChunkRepository chunks, BlobStore blobs,
                        AclService acl, UserRepository users, AuditService audit,
                        NodeAccess access, ShareService shares, MutationLock lock,
                        LibraryRepository libraries, FileEvents events) {
        this.libraries = libraries;
        this.events = events;
        this.nodes = nodes;
        this.versions = versions;
        this.chunks = chunks;
        this.blobs = blobs;
        this.acl = acl;
        this.users = users;
        this.audit = audit;
        this.lock = lock;
        this.access = access;
        this.shares = shares;
    }

    public record NodeDto(UUID id, UUID parentId, String name, String kind, long sizeBytes,
                          Instant updatedAt, Instant trashedAt, String ownerDisplayName,
                          Set<String> capabilities) {}

    public record VersionDto(int versionNo, long sizeBytes, String mimeType,
                             String manifestSha256, Instant createdAt) {}

    public record ContentStream(InputStream stream, long totalSize, long start, long length) {}

    // ---------------------------------------------------------------- 查询

    /** 每个用户一个私有根(父节点为 null,名称:我的文件-<username>)。 */
    @Transactional
    public Node ensureUserHome(User owner) {
        return nodes.findByParentIdIsNullAndOwnerIdAndTrashedAtIsNull(owner.getId())
            .orElseGet(() -> {
                lock.acquire();
                return nodes.findByParentIdIsNullAndOwnerIdAndTrashedAtIsNull(owner.getId())
                    .orElseGet(() -> nodes.save(Node.dir(owner, null, "我的文件-" + owner.getUsername())));
            });
    }

    @Transactional
    public Node homeOf(SessionPrincipal me) {
        User user = users.findById(me.userId()).orElseThrow(() -> new BusinessException(
            ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "用户不存在"));
        return ensureUserHome(user);
    }

    /** 列出目录内容;parentId 为空时返回调用者私有根的内容。 */
    @Transactional
    public List<NodeDto> list(SessionPrincipal me, UUID parentId) {
        return list(me, parentId, null);
    }

    @Transactional
    public List<NodeDto> list(SessionPrincipal me, UUID parentId, UUID shareRootId) {
        if (parentId == null && shareRootId != null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "共享浏览需要 parentId");
        }
        return shares.children(me, parentId == null ? homeOf(me).getId() : parentId, shareRootId);
    }

    @Transactional(readOnly = true)
    public List<NodeDto> listTrash(SessionPrincipal me) {
        return nodes.findByOwnerIdAndTrashedAtIsNotNullOrderByTrashedAtDesc(me.userId())
            .stream().map(n -> shares.describe(me, n)).toList();
    }

    @Transactional(readOnly = true)
    public List<VersionDto> listVersions(SessionPrincipal me, UUID nodeId) {
        Node node = requireFile(nodeId);
        require(node, me, 'r');
        return versions.findAllByNodeIdOrderByVersionNoDesc(nodeId).stream()
            .map(v -> new VersionDto(v.getVersionNo(), v.getSizeBytes(), v.getMimeType(),
                v.getManifestSha256(), v.getCreatedAt()))
            .toList();
    }

    // ---------------------------------------------------------------- 变更

    @Transactional
    public NodeDto createDir(SessionPrincipal me, UUID parentId, String name) {
        NodeNames.validate(name);
        lock.acquire();
        Node parent = access.require(me, parentId == null ? homeOf(me).getId() : parentId, "CREATE");
        access.requireAvailable(me, parent, name);
        Node node = nodes.save(Node.dir(parent.getOwner(), parent, name));
        audit.record(me.userId(), "NODE_CREATE_DIR", "NODE", node.getId().toString(), Map.of("name", name));
        return shares.describe(me, node);
    }

    @Transactional
    public NodeDto rename(SessionPrincipal me, UUID nodeId, String newName) {
        NodeNames.validate(newName);
        lock.acquire();
        Node node = access.require(me, nodeId, "RENAME");
        access.requireAvailable(me, node.getParent(), newName);
        String oldName = node.getName();
        node.setName(newName);
        events.afterCommit(Set.of(), libraries.findIdsByRoots(nodes.findAncestorChainIds(nodeId)));
        audit.record(me.userId(), "NODE_RENAME", "NODE", nodeId.toString(),
            Map.of("oldName", oldName, "newName", newName));
        return shares.describe(me, node);
    }

    /** 删除 = 进回收站(软删除,可恢复,FR-FS-03)。 */
    @Transactional
    public void trash(SessionPrincipal me, UUID nodeId) {
        lock.acquire();
        Node node = requireNodeForUpdate(nodeId);
        if (node.getTrashedAt() != null && (me.isAdmin() || node.getOwner().getId().equals(me.userId()))) return;
        access.require(me, nodeId, "TRASH");
        node.setTrashedAt(Instant.now());
        audit.record(me.userId(), "NODE_TRASH", "NODE", nodeId.toString(), Map.of("name", node.getName()));
    }

    @Transactional
    public NodeDto restore(SessionPrincipal me, UUID nodeId) {
        lock.acquire();
        Node node = requireNodeForUpdate(nodeId);
        if (node.getTrashedAt() == null) {
            throw new BusinessException(ErrorCode.TRASH_RESTORE_CONFLICT,
                HttpStatus.CONFLICT, "节点不在回收站中");
        }
        Node parent = node.getParent();
        if (parent == null) {
            throw new BusinessException(ErrorCode.TRASH_RESTORE_CONFLICT,
                HttpStatus.CONFLICT, "根节点不能从回收站恢复");
        }
        require(parent, me, 'w');
        String base = node.getName();
        access.requireDestination(me, parent, base);
        String candidate = base;
        for (int suffix = 1; nodes.existsByParentIdAndNameAndTrashedAtIsNull(parent.getId(), candidate); suffix++) {
            candidate = suffix == 1 ? base + " (restored)" : base + " (restored " + suffix + ")";
        }
        node.setName(candidate);
        node.setTrashedAt(null);
        audit.record(me.userId(), "NODE_RESTORE", "NODE", nodeId.toString(), Map.of("name", node.getName()));
        return shares.describe(me, node);
    }

    // ---------------------------------------------------------------- 内容读取

    /**
     * 读取文件内容的指定区间(Range 下载)。start 从 0 计,length 为字节数。
     * 只打开需要的分块,避免大文件全量加载。
     */
    @Transactional(readOnly = true)
    public ContentStream content(SessionPrincipal me, UUID nodeId, long start, long length) {
        Node node = requireFile(nodeId);
        require(node, me, 'r');
        FileVersion version = versions.findTopByNodeIdOrderByVersionNoDesc(nodeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND,
                HttpStatus.NOT_FOUND, "文件没有可用版本"));
        long total = version.getSizeBytes();
        if (start < 0 || start > total) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, "Range 起点越界: " + start);
        }
        long len = Math.min(length, total - start);
        List<VersionChunk> all = chunks.findAllByVersionIdOrderBySeqAsc(version.getId());
        int chunkSize = all.isEmpty() ? 1 : (int) all.get(0).getSizeBytes();
        int firstSeq = chunkSize <= 0 ? 0 : (int) (start / chunkSize);
        long skipInFirst = chunkSize <= 0 ? 0 : start % chunkSize;
        // 只打开区间覆盖到的分块(避免大文件 Range 请求打开全部块,读完放大与 FD 耗尽)
        int lastSeq = firstSeq;
        if (len > 0 && chunkSize > 0) {
            lastSeq = (int) ((start + len - 1) / chunkSize);
        }

        List<InputStream> parts = new ArrayList<>();
        for (int i = firstSeq; i <= lastSeq && i < all.size(); i++) {
            VersionChunk c = all.get(i);
            try {
                parts.add(blobs.open(c.getBlobHash()));
            } catch (IOException e) {
                throw new UncheckedIOException("读取分块失败: " + c.getBlobHash(), e);
            }
        }
        InputStream joined = Streams.concat(parts);
        try {
            long toSkip = skipInFirst;
            while (toSkip > 0) {
                long skipped = joined.skip(toSkip);
                if (skipped <= 0) {
                    break;
                }
                toSkip -= skipped;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("定位读取起点失败", e);
        }
        return new ContentStream(Streams.limit(joined, len), total, start, len);
    }

    /** 媒体 job 等内部受信调用:按版本打开完整内容流(不校验 ACL,不暴露给 HTTP 层)。 */
    public InputStream openVersion(UUID versionId) {
        // 惰性开流(R19):EXIF/mvhd 只读文件头,不应为 2GB 视频同时打开数百个分块 FD
        List<Streams.Opener> parts = new ArrayList<>();
        for (VersionChunk c : chunks.findAllByVersionIdOrderBySeqAsc(versionId)) {
            String blobHash = c.getBlobHash();
            parts.add(() -> blobs.open(blobHash));
        }
        return Streams.lazyConcat(parts);
    }

    // ---------------------------------------------------------------- 内部

    /** 当前版本大小(用于 Range 计算)。 */
    @Transactional(readOnly = true)
    public long sizeOf(SessionPrincipal me, UUID nodeId) {
        Node node = requireFile(nodeId);
        require(node, me, 'r');
        return versions.findTopByNodeIdOrderByVersionNoDesc(nodeId)
            .map(FileVersion::getSizeBytes)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND,
                HttpStatus.NOT_FOUND, "文件没有可用版本"));
    }

    /** 断言当前主体对节点拥有指定权限(供上传等跨服务入口调用)。 */
    @Transactional(readOnly = true)
    public void assertCan(SessionPrincipal me, UUID nodeId, char perm) {
        require(requireNode(nodeId), me, perm);
    }

    /** 载入节点并要求调用者对其有读权限(brief 交付面:resolveNode/loadOwnedNode 的等价实现)。 */
    @Transactional(readOnly = true)
    public Node loadOwnedNode(SessionPrincipal me, UUID nodeId) {
        Node node = requireNode(nodeId);
        require(node, me, 'r');
        return node;
    }

    @Transactional(readOnly = true)
    public Node requireNode(UUID nodeId) {
        return nodes.findById(nodeId).orElseThrow(() -> nodeNotFound(nodeId));
    }

    private Node requireNodeForUpdate(UUID nodeId) {
        return nodes.findByIdForUpdate(nodeId).orElseThrow(() -> nodeNotFound(nodeId));
    }

    private BusinessException nodeNotFound(UUID nodeId) {
        return new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "节点不存在: " + nodeId);
    }

    private Node requireFile(UUID nodeId) {
        Node node = requireNode(nodeId);
        if (node.getKind() != Node.Kind.FILE) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "目标不是文件");
        }
        return node;
    }

    private void require(Node node, SessionPrincipal me, char perm) {
        if (!acl.hasPermission(me, node.getId(), perm)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN,
                "无权访问该节点");
        }
    }
}
