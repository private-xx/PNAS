package com.pnas.server.stream;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@Component
class StreamNodeAccess {

    private final NodeRepository nodes;
    private final AclService acl;

    StreamNodeAccess(NodeRepository nodes, AclService acl) {
        this.nodes = nodes;
        this.acl = acl;
    }

    Node requireActiveDirectory(UUID nodeId) {
        Node node = nodes.findById(nodeId).orElseThrow(StreamNodeAccess::notFound);
        if (node.getKind() != Node.Kind.DIR || activePath(node).isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "媒体库根节点须为未回收的目录");
        }
        return node;
    }

    boolean isActiveDirectory(UUID nodeId) {
        return nodes.findById(nodeId)
            .filter(node -> node.getKind() == Node.Kind.DIR && !activePath(node).isEmpty())
            .isPresent();
    }

    boolean canReadDirectory(SessionPrincipal me, UUID nodeId) {
        return isActiveDirectory(nodeId) && canRead(me, nodeId);
    }

    boolean canRead(SessionPrincipal me, UUID nodeId) {
        return acl.hasPermission(me, nodeId, 'r');
    }

    Node requireReadableFile(SessionPrincipal me, UUID nodeId, UUID rootId) {
        Node node = nodes.findById(nodeId).orElseThrow(StreamNodeAccess::notFound);
        Set<UUID> path = activePath(node);
        if (node.getKind() != Node.Kind.FILE || path.isEmpty()
                || (rootId != null && !path.contains(rootId)) || !canRead(me, nodeId)) {
            throw notFound();
        }
        return node;
    }

    /** 回收目录时子节点不打软删除标记，读取前检查完整父链。 */
    private static Set<UUID> activePath(Node node) {
        var ids = new HashSet<UUID>();
        for (Node current = node; current != null; current = current.getParent()) {
            if (current.getTrashedAt() != null || !ids.add(current.getId())) {
                return Set.of();
            }
        }
        return ids;
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "媒体节点不存在");
    }
}
