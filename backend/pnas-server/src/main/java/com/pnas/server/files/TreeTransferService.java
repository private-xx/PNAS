package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FilesService.NodeDto;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.LegacyAccessGuard;
import com.pnas.server.iam.ShareService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.stream.LibraryRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 每个选中项一个事务。复制先取维护锁；移动、复制均在树锁下按固定顺序锁行并复核两端活动路径与权限。 */
@Service
public class TreeTransferService {
    private final MaintenanceLock maintenance;
    private final MutationLock lock;
    private final NodeRepository nodes;
    private final NodeAccess access;
    private final LegacyAccessGuard legacy;
    private final ShareService shares;
    private final UserRepository users;
    private final FileVersionRepository versions;
    private final VersionWriter writer;
    private final LibraryRepository libraries;
    private final FileEvents events;
    private final AuditService audit;

    public TreeTransferService(MutationLock lock, NodeRepository nodes, NodeAccess access, LegacyAccessGuard legacy,
                               ShareService shares, UserRepository users, FileVersionRepository versions,
                               VersionWriter writer, LibraryRepository libraries, FileEvents events, AuditService audit,
                               MaintenanceLock maintenance) {
        this.maintenance = maintenance;
        this.lock = lock;
        this.nodes = nodes;
        this.access = access;
        this.legacy = legacy;
        this.shares = shares;
        this.users = users;
        this.versions = versions;
        this.writer = writer;
        this.libraries = libraries;
        this.events = events;
        this.audit = audit;
    }

    private record Selection(List<Node> tree, List<Node> destination, String name) {}

    private Selection prepare(SessionPrincipal me, UUID id, UUID destParentId, String name, String action) {
        if (destParentId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "必须指定目标目录");
        }
        lock.acquire();
        var tree = nodes.lockActiveTree(id, destParentId);
        Node source = access.require(me, id, action);
        Node parent = access.require(me, destParentId, "CREATE");
        String targetName = NodeNames.validate(name == null ? source.getName() : name);
        var destination = access.requireActive(destParentId);
        if (destination.stream().anyMatch(n -> n.getId().equals(id))) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "目标不能是自身或后代");
        }
        access.requireAvailable(me, parent, targetName);
        return new Selection(tree, destination, targetName);
    }

    @Transactional
    public NodeDto move(SessionPrincipal me, UUID id, UUID destParentId, String name) {
        var selection = prepare(me, id, destParentId, name, "MOVE");
        Node source = selection.tree().getFirst();
        var from = access.requireActive(source.getParent().getId());
        var to = selection.destination();
        if (!from.getLast().getId().equals(to.getLast().getId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "不能跨私人根移动");
        }
        if (legacy.containsBoundary(id) || !ownershipRoot(from).equals(ownershipRoot(to))) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "不能跨越或移动历史权属边界");
        }
        access.requireMoveScope(me, selection.tree(), from, to);
        source.setParent(to.getFirst());
        source.setName(selection.name());
        audit.record(me.userId(), "NODE_MOVE", "NODE", id.toString(),
            Map.of("fromParentId", from.getFirst().getId(), "destParentId", destParentId));
        var roots = new HashSet<UUID>();
        roots.add(id);
        from.forEach(n -> roots.add(n.getId()));
        to.forEach(n -> roots.add(n.getId()));
        events.afterCommit(Set.of(), libraries.findIdsByRoots(roots));
        return shares.describe(me, source);
    }

    /** 只比较两端属主会漏掉甲→乙→甲，以及同一旧属主的两个独立子树。 */
    private UUID ownershipRoot(List<Node> path) {
        Node root = path.getFirst();
        for (Node parent : path) {
            if (!root.getOwner().getId().equals(parent.getOwner().getId())) break;
            root = parent;
        }
        return root.getId();
    }

    @Transactional
    public NodeDto copy(SessionPrincipal me, UUID id, UUID destParentId, String name) {
        maintenance.sharedUntilCompletion();
        var selection = prepare(me, id, destParentId, name, "COPY");
        var tree = selection.tree();
        for (Node child : tree.subList(1, tree.size())) {
            access.require(me, child.getId(), "READ");
        }

        Node destination = selection.destination().getFirst();
        var actor = users.getReferenceById(me.userId());
        var copies = new HashMap<UUID, Node>();
        var scans = new HashSet<UUID>();
        for (Node original : tree) {
            boolean root = original.getId().equals(id);
            Node parent = root ? destination : copies.get(original.getParent().getId());
            String newName = root ? selection.name() : NodeNames.validate(original.getName());
            Node copy;
            if (original.getKind() == Node.Kind.DIR) {
                copy = nodes.save(Node.dir(destination.getOwner(), parent, newName));
            } else {
                var current = versions.findTopByNodeIdOrderByVersionNoDesc(original.getId()).orElseThrow(() ->
                    new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "源文件缺少可用版本"));
                copy = nodes.save(Node.file(destination.getOwner(), parent, newName));
                scans.add(writer.append(copy, actor, writer.from(current)).getId());
            }
            copies.put(original.getId(), copy);
        }
        Node result = copies.get(id);
        audit.record(me.userId(), "NODE_COPY", "NODE", result.getId().toString(),
            Map.of("sourceId", id, "destParentId", destParentId, "count", tree.size()));
        events.afterCommit(scans, libraries.findIdsByRoots(selection.destination().stream().map(Node::getId).toList()));
        return shares.describe(me, result);
    }
}
