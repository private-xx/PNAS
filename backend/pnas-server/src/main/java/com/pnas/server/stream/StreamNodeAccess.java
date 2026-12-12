package com.pnas.server.stream;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.NodeAccess;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
class StreamNodeAccess {

    private final NodeRepository nodes;
    private final NodeAccess access;

    StreamNodeAccess(NodeRepository nodes, NodeAccess access) {
        this.nodes = nodes;
        this.access = access;
    }

    Node requireActiveDirectory(UUID nodeId) {
        Node node = nodes.findById(nodeId).orElseThrow(StreamNodeAccess::notFound);
        if (node.getKind() != Node.Kind.DIR || access.activeChain(nodeId).isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "媒体库根节点须为未回收的目录");
        }
        return node;
    }

    boolean isActiveDirectory(UUID nodeId) {
        var chain = access.activeChain(nodeId);
        return !chain.isEmpty() && chain.getFirst().getKind() == Node.Kind.DIR;
    }

    boolean canReadDirectory(SessionPrincipal me, UUID nodeId) {
        var chain = access.activeChain(nodeId);
        return !chain.isEmpty() && chain.getFirst().getKind() == Node.Kind.DIR && access.hasPermission(me, chain, 'r');
    }

    boolean canRead(SessionPrincipal me, UUID nodeId) {
        return access.hasPermission(me, nodeId, 'r');
    }

    Node requireReadableFile(SessionPrincipal me, UUID nodeId, UUID rootId) {
        var chain = access.activeChain(nodeId);
        if (chain.isEmpty() || chain.getFirst().getKind() != Node.Kind.FILE
                || (rootId != null && chain.stream().noneMatch(node -> node.getId().equals(rootId)))
                || !access.hasPermission(me, chain, 'r')) {
            throw notFound();
        }
        return chain.getFirst();
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "媒体节点不存在");
    }
}
