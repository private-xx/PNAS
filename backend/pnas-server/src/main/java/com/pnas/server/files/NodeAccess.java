package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.backup.BackupPathPolicy;
import com.pnas.server.backup.BackupPathPolicy.Zone;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclEvaluator;
import com.pnas.server.iam.AclRepository;
import com.pnas.server.iam.domain.AclEntry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** 活动性在授权之前检查。这里不依赖 AclService，历史差异计算仍可独立使用 AclEvaluator。 */
@Component
@Transactional(readOnly = true)
public class NodeAccess {
    private final NodeRepository nodes;
    private final AclRepository entries;
    private final AclEvaluator evaluator;
    private final BackupPathPolicy backups;

    /** 仅用于独立的父链完整性测试。 */
    NodeAccess(NodeRepository nodes, AclRepository entries) {
        this(nodes, entries, null, null);
    }

    @Autowired
    public NodeAccess(NodeRepository nodes, AclRepository entries, AclEvaluator evaluator, BackupPathPolicy backups) {
        this.nodes = nodes;
        this.entries = entries;
        this.evaluator = evaluator;
        this.backups = backups;
    }

    /** 自身到真实根。递归查询遇环或缺失父节点会提前结束，不能将截断处当作根。 */
    public List<Node> activeChain(UUID id) {
        var chain = nodes.findAncestorChain(id);
        if (chain.isEmpty() || chain.getLast().getParent() != null) return List.of();
        for (int i = 0; i < chain.size(); i++) {
            Node node = chain.get(i);
            if (node.getTrashedAt() != null || (i > 0 && node.getKind() != Node.Kind.DIR)) return List.of();
        }
        return chain;
    }

    public List<Node> requireActive(UUID id) {
        var chain = activeChain(id);
        if (!chain.isEmpty()) return chain;
        if (!nodes.existsById(id)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "节点不存在");
        }
        throw forbidden();
    }

    private BusinessException forbidden() {
        return new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "无权访问该节点");
    }

    /** 操作入口与能力展示共用判定。写操作由调用方在取树锁之后进入。 */
    public Node require(SessionPrincipal me, UUID id, String action) {
        var chain = requireActive(id);
        Node node = chain.getFirst();
        if (("CREATE".equals(action) || "UPLOAD".equals(action)) && node.getKind() != Node.Kind.DIR) {
            throw new BusinessException(ErrorCode.PARENT_NOT_DIRECTORY, HttpStatus.BAD_REQUEST, "目标不是目录");
        }
        if ("TRASH".equals(action) && node.getParent() == null && manages(me, node)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "不能删除根目录");
        }
        boolean structural = "RENAME".equals(action) || "MOVE".equals(action) || "TRASH".equals(action);
        boolean direct = structural && node.getKind() == Node.Kind.DIR && !manages(me, node)
            && entries.findDirectRoots(me.userId()).contains(id);
        var parents = chain.subList(1, chain.size());
        boolean parentWritable = ("RENAME".equals(action) || "MOVE".equals(action)) && hasPermission(me, parents, 'w');
        var perms = evaluator.permissions(me, node, parents);
        if (!allowed(me, node, backups.classifyChild(node, parents), perms, parentWritable, direct, action)) {
            throw forbidden();
        }
        return node;
    }

    /** 目的节点还不存在时，亦不能从上级共享预占或改名移入备份路径。 */
    public void requireDestination(SessionPrincipal me, Node parent, String name) {
        if (!canUseDestination(me, parent, name)) throw forbidden();
    }

    private boolean canUseDestination(SessionPrincipal me, Node parent, String name) {
        return !BackupPathPolicy.isBackupLocation(parent, name) || manages(me, parent);
    }

    public void requireAvailable(SessionPrincipal me, Node parent, String name) {
        requireDestination(me, parent, name);
        if (nodes.existsByParentIdAndNameAndTrashedAtIsNull(parent.getId(), name)) {
            throw new BusinessException(ErrorCode.NAME_CONFLICT, HttpStatus.CONFLICT, "同目录下已存在同名节点");
        }
    }

    /** 两条父链均从直接父开始。直接入口须实际可读，根以下不能跳过不可读的中间目录。 */
    public void requireMoveScope(SessionPrincipal me, List<Node> tree, List<Node> from, List<Node> to) {
        if (manages(me, tree.getFirst())) return;
        var direct = entries.findDirectRoots(me.userId());
        if (!shareRoot(me, from, direct).equals(shareRoot(me, to, direct))
                || !inheritedRules(from).equals(inheritedRules(to))) throw forbidden();

        requireMutableDescendants(me, tree);
    }

    /** 所选项已按 TRASH 检查。协作者还必须在可读共享入口内，不能仅凭孤立的 d 删除。 */
    public void requireTrashScope(SessionPrincipal me, Node node) {
        if (manages(me, node)) return;
        UUID parent = node.getParent().getId();
        shareRoot(me, requireActive(parent), entries.findDirectRoots(me.userId()));
        if (node.getKind() == Node.Kind.DIR) {
            requireMutableDescendants(me, nodes.lockActiveTree(node.getId(), parent));
        }
    }

    private void requireMutableDescendants(SessionPrincipal me, List<Node> tree) {
        // 移动和回收都要保护活动后代，即便只授权给第三人。
        // 分批限制 IN 参数数量，避免大目录超出数据库绑定上限。
        final int batchSize = 1000;
        for (int i = 1; i < tree.size(); i += batchSize) {
            var batch = tree.subList(i, Math.min(i + batchSize, tree.size()));
            if (!entries.findByNodeIdIn(batch.stream().map(Node::getId).toList()).isEmpty()) throw forbidden();
        }
        for (Node child : tree.subList(1, tree.size())) {
            var path = requireActive(child.getId());
            var perms = evaluator.permissions(me, child, path.subList(1, path.size()));
            if (!perms.contains('r') || !perms.contains('d')) throw forbidden();
        }
    }

    private UUID shareRoot(SessionPrincipal me, List<Node> chain, Set<UUID> direct) {
        for (int i = 0; i < chain.size(); i++) {
            if (!hasPermission(me, chain.subList(i, chain.size()), 'r')) throw forbidden();
            UUID id = chain.get(i).getId();
            if (direct.contains(id)) return id;
        }
        throw forbidden();
    }

    private record Rule(AclEntry.PrincipalType type, UUID subject, Set<Character> permissions) {
        static Rule of(AclEntry entry) {
            String perms = entry.getPerms();
            Set<Character> rights = perms.contains("-") ? Set.of('-')
                : perms.chars().mapToObj(c -> (char) c).collect(Collectors.toSet());
            return new Rule(entry.getPrincipalType(), entry.getPrincipalId(), rights);
        }
    }

    /** 保留非空授权层的先后与同层并集关系；全链拒绝也参与比较，不能只比较操作者。 */
    private List<Set<Rule>> inheritedRules(List<Node> chain) {
        var ids = chain.stream().map(Node::getId).toList();
        var levels = entries.findByNodeIdIn(ids).stream().filter(AclEntry::isInherited)
            .collect(Collectors.groupingBy(e -> e.getNode().getId(), Collectors.mapping(Rule::of, Collectors.toSet())));
        return ids.stream().filter(levels::containsKey).map(levels::get).toList();
    }

    public Set<String> trashCapabilities(SessionPrincipal me, Node node) {
        Node parent = node.getParent();
        if (!manages(me, node) || parent == null) return Set.of();
        var parents = activeChain(parent.getId());
        if (parents.isEmpty() || parent.getKind() != Node.Kind.DIR || !hasPermission(me, parents, 'w')) return Set.of();
        if (!canUseDestination(me, parent, node.getName())) return Set.of();
        boolean protectedRoot = backups.classifyChild(node, parents).protectedRoot();
        return me.sessionId() == null || protectedRoot ? Set.of("RESTORE") : Set.of("RESTORE", "PERMANENT");
    }

    boolean manages(SessionPrincipal me, Node node) {
        return me.isAdmin() || node.getOwner().getId().equals(me.userId());
    }

    public boolean hasPermission(SessionPrincipal me, UUID id, char perm) {
        return hasPermission(me, activeChain(id), perm);
    }

    public boolean hasPermission(SessionPrincipal me, List<Node> chain, char perm) {
        if (chain.isEmpty()) return false;
        return evaluator.permissions(me, chain.getFirst(), chain.subList(1, chain.size())).contains(perm);
    }

    private static final Set<String> ACTIONS = Set.of("READ", "COPY", "CREATE", "UPLOAD", "RENAME", "MOVE",
        "TRASH", "HISTORY", "ROLLBACK", "SHARE");

    /** 列表沿用批量取得的入口和父目录信息，不逐项重新查询。 */
    public Set<String> capabilities(SessionPrincipal me, Node node, List<Node> parents, Set<Character> perms,
                                    boolean parentWritable, boolean directRoot) {
        Zone zone = backups.classifyChild(node, parents);
        var result = new HashSet<String>();
        for (String action : ACTIONS) {
            if (allowed(me, node, zone, perms, parentWritable, directRoot, action)) result.add(action);
        }
        return Set.copyOf(result);
    }

    private boolean allowed(SessionPrincipal me, Node node, Zone zone, Set<Character> perms,
                            boolean parentWritable, boolean directRoot, String action) {
        boolean directory = node.getKind() == Node.Kind.DIR;
        boolean manager = manages(me, node);
        boolean mutable = node.getParent() != null && !zone.protectedRoot() && (!directRoot || manager);
        return switch (action) {
            case "READ" -> perms.contains('r');
            case "COPY" -> node.getParent() != null && perms.contains('r');
            case "CREATE", "UPLOAD" -> directory && perms.contains('w');
            case "OVERWRITE" -> !directory && perms.contains('w');
            case "RENAME" -> mutable && parentWritable && perms.contains('w');
            case "TRASH" -> mutable && perms.contains('d');
            case "MOVE" -> mutable && parentWritable && perms.contains('r') && perms.contains('d');
            case "HISTORY", "ROLLBACK" -> manager && !directory;
            case "SHARE" -> manager && directory && me.sessionId() != null;
            default -> false;
        };
    }
}
