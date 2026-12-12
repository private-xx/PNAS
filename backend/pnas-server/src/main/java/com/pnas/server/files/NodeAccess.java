package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 活动性在授权之前检查。这里不依赖 AclService，历史差异计算仍可独立使用 AclEvaluator。 */
@Component
@Transactional(readOnly = true)
public class NodeAccess {
    private final NodeRepository nodes;
    private final AclRepository entries;

    public NodeAccess(NodeRepository nodes, AclRepository entries) {
        this.nodes = nodes;
        this.entries = entries;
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

    public void requireMutableEntry(SessionPrincipal me, Node node) {
        if (node.getKind() == Node.Kind.DIR && !me.isAdmin()
                && entries.findDirectRoots(me.userId()).contains(node.getId())) throw forbidden();
    }

    private BusinessException forbidden() {
        return new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "无权访问该节点");
    }

    /** 仅用于已验证活动的节点；接收者对嵌套的直接入口也不能执行结构操作。 */
    public Set<String> capabilities(SessionPrincipal me, Node node, Set<Character> perms,
                                    boolean parentWritable, boolean directRoot) {
        var result = new HashSet<String>();
        boolean directory = node.getKind() == Node.Kind.DIR;
        boolean manager = perms.contains('a');
        if (perms.contains('r')) {
            result.add("READ");
            if (node.getParent() != null) result.add("COPY");
        }
        if (directory && perms.contains('w')) {
            result.add("CREATE");
            result.add("UPLOAD");
        }
        if (node.getParent() != null && (!directRoot || manager)) {
            if (parentWritable && perms.contains('w')) result.add("RENAME");
            if (perms.contains('d')) {
                result.add("TRASH");
                if (parentWritable && perms.contains('r')) result.add("MOVE");
            }
        }
        if (manager && !directory) {
            result.add("HISTORY");
            result.add("ROLLBACK");
        }
        if (manager && directory && me.sessionId() != null) result.add("SHARE");
        return Set.copyOf(result);
    }
}
