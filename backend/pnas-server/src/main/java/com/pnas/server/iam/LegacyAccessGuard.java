package com.pnas.server.iam;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.NodeRepository;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
public class LegacyAccessGuard {
    private final NodeRepository nodes;
    private final UserRepository users;
    private final AclEvaluator evaluator;
    private final EntityManager entityManager;

    public LegacyAccessGuard(NodeRepository nodes, UserRepository users,
                             AclEvaluator evaluator, EntityManager entityManager) {
        this.nodes = nodes;
        this.users = users;
        this.evaluator = evaluator;
        this.entityManager = entityManager;
    }

    private record Target(SessionPrincipal subject, UUID nodeId) {}

    /** 调用方在 MutationLock 内确定受影响的规则起点和成员。角色不属于本次变更。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void check(Set<UUID> nodeIds, Set<UUID> userIds, Runnable change) {
        var before = snapshot(nodeIds, userIds);
        change.run();
        entityManager.flush();
        before.forEach((target, oldPermissions) -> {
            var current = evaluator.permissions(target.subject(), target.nodeId());
            if (!oldPermissions.containsAll(current)) {
                throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT,
                    "此变更会扩大历史子树权限，请先撤销冲突的正向授权");
            }
        });
    }

    private Map<Target, Set<Character>> snapshot(Set<UUID> nodeIds, Set<UUID> userIds) {
        if (nodeIds.isEmpty() || userIds.isEmpty()) return Map.of();
        var protectedIds = nodes.findProtectedNodeIds(nodeIds);
        if (protectedIds.isEmpty()) return Map.of();

        var result = new HashMap<Target, Set<Character>>();
        for (var user : users.findAllById(userIds)) {
            var subject = new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), null);
            for (UUID id : protectedIds) {
                result.put(new Target(subject, id), evaluator.permissions(subject, id));
            }
        }
        return result;
    }

    @Transactional(readOnly = true)
    public boolean containsBoundary(UUID rootId) {
        return nodes.containsBoundary(rootId);
    }
}
