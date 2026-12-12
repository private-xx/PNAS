package com.pnas.server.iam;

import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.backup.BackupPathPolicy;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.domain.AclEntry;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** 仅计算授权，不过滤回收状态；历史子树按恢复后可用的权限比较。 */
@Component
public class AclEvaluator {
    private static final Set<Character> FULL = Set.of('r', 'w', 'd', 'a');
    private final NodeRepository nodes;
    private final AclRepository acls;
    private final GroupRepository groups;

    public AclEvaluator(NodeRepository nodes, AclRepository acls, GroupRepository groups) {
        this.nodes = nodes;
        this.acls = acls;
        this.groups = groups;
    }

    @Transactional(readOnly = true)
    public boolean hasPermission(SessionPrincipal me, UUID nodeId, char perm) {
        return permissions(me, nodeId).contains(perm);
    }

    Set<Character> permissions(SessionPrincipal me, UUID nodeId) {
        // 历史差异检查不能使用 activeChain：回收中的节点也要按恢复后的权限比较。
        var path = nodes.findAncestorChain(nodeId);
        if (path.isEmpty()) return Set.of();
        return permissions(me, path.getFirst(), path.subList(1, path.size()));
    }

    /** 父链从直接父节点到真实根，活动节点的判权与列表可复用已读取的链。 */
    public Set<Character> permissions(SessionPrincipal me, Node node, List<Node> parents) {
        if (me.isAdmin() || node.getOwner().getId().equals(me.userId())) return FULL;

        UUID nodeId = node.getId();
        var groupIds = Set.copyOf(groups.findGroupIdsByUserId(me.userId()));
        var chain = new ArrayList<UUID>(parents.size() + 1);
        chain.add(nodeId);
        for (Node parent : parents) chain.add(parent.getId());
        var rules = acls.findByNodeIdIn(chain).stream()
            .filter(e -> e.getPrincipalType() == AclEntry.PrincipalType.USER
                ? e.getPrincipalId().equals(me.userId()) : groupIds.contains(e.getPrincipalId()))
            .filter(e -> e.getNode().getId().equals(nodeId) || e.isInherited())
            .collect(Collectors.groupingBy(e -> e.getNode().getId()));

        // 仅合并最近命中层，但更远的显式拒绝仍优先。管理权不来自条目。
        Set<Character> result = new HashSet<>();
        boolean matched = false;
        for (UUID id : chain) {
            List<AclEntry> level = rules.get(id);
            if (level == null) continue;
            for (AclEntry rule : level) {
                if (rule.getPerms().contains("-")) return Set.of();
                if (!matched) {
                    for (char perm : rule.getPerms().toCharArray()) {
                        if (perm == 'r' || perm == 'w' || perm == 'd') result.add(perm);
                    }
                }
            }
            matched = true;
        }
        // 先选层、合并和处理拒绝，再裁剪，不能让纯 w/d 条目穿透到上级的 r。
        if (BackupPathPolicy.isBackupArea(node, parents)) result.retainAll(Set.of('r'));
        return Set.copyOf(result);
    }
}
