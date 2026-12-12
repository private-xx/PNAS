package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.backup.BackupPathPolicy;
import com.pnas.server.backup.BackupPathPolicy.Zone;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclEvaluator;
import com.pnas.server.iam.AclRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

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
        boolean parentWritable = ("RENAME".equals(action) || "MOVE".equals(action)) && chain.size() > 1
            && hasPermission(me, chain.subList(1, chain.size()), 'w');
        if (!allowed(me, node, backups.classify(chain), p -> evaluator.hasPermission(me, id, p),
                parentWritable, direct, action)) throw forbidden();
        return node;
    }

    /** 目的节点还不存在时，亦不能从上级共享预占或改名移入备份路径。 */
    public void requireDestination(SessionPrincipal me, Node parent, String name) {
        if (BackupPathPolicy.isBackupLocation(parent, name) && !manages(me, parent)) throw forbidden();
    }

    public Set<String> trashCapabilities(SessionPrincipal me, Node node) {
        if (!manages(me, node) || node.getParent() == null) return Set.of();
        boolean protectedRoot = backups.classify(node.getId()).protectedRoot();
        return me.sessionId() == null || protectedRoot ? Set.of("RESTORE") : Set.of("RESTORE", "PERMANENT");
    }

    private boolean manages(SessionPrincipal me, Node node) {
        return me.isAdmin() || node.getOwner().getId().equals(me.userId());
    }

    public boolean hasPermission(SessionPrincipal me, UUID id, char perm) {
        return hasPermission(me, activeChain(id), perm);
    }

    public boolean hasPermission(SessionPrincipal me, List<Node> chain, char perm) {
        if (chain.isEmpty()) return false;
        Node node = chain.getFirst();
        if ((perm == 'w' || perm == 'd') && !manages(me, node) && backups.classify(chain) != Zone.ORDINARY) {
            return false;
        }
        return evaluator.hasPermission(me, node.getId(), perm);
    }

    private static final Set<String> ACTIONS = Set.of("READ", "COPY", "CREATE", "UPLOAD", "RENAME", "MOVE",
        "TRASH", "HISTORY", "ROLLBACK", "SHARE");

    /** 列表沿用批量取得的入口和父目录信息，不逐项重新查询。 */
    public Set<String> capabilities(SessionPrincipal me, Node node, List<Node> parents, Set<Character> perms,
                                    boolean parentWritable, boolean directRoot) {
        Zone zone = backups.classifyChild(node, parents);
        var result = new HashSet<String>();
        for (String action : ACTIONS) {
            if (allowed(me, node, zone, perms::contains, parentWritable, directRoot, action)) result.add(action);
        }
        return Set.copyOf(result);
    }

    private boolean allowed(SessionPrincipal me, Node node, Zone zone, Predicate<Character> has,
                            boolean parentWritable, boolean directRoot, String action) {
        boolean directory = node.getKind() == Node.Kind.DIR;
        boolean manager = manages(me, node);
        boolean writableArea = manager || zone == Zone.ORDINARY;
        boolean mutable = writableArea && node.getParent() != null && !zone.protectedRoot() && (!directRoot || manager);
        return switch (action) {
            case "READ" -> has.test('r');
            case "COPY" -> node.getParent() != null && has.test('r');
            case "CREATE", "UPLOAD" -> directory && writableArea && has.test('w');
            case "OVERWRITE" -> !directory && writableArea && has.test('w');
            case "RENAME" -> mutable && parentWritable && has.test('w');
            case "TRASH" -> mutable && has.test('d');
            case "MOVE" -> mutable && parentWritable && has.test('r') && has.test('d');
            case "HISTORY", "ROLLBACK" -> manager && !directory;
            case "SHARE" -> manager && directory && me.sessionId() != null;
            default -> false;
        };
    }
}
