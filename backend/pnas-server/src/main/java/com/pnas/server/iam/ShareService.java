package com.pnas.server.iam;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FilesService.NodeDto;
import com.pnas.server.files.NodeAccess;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ShareService {
    public record Target(String principalType, UUID principalId, String displayName) {}

    private final AclRepository entries;
    private final NodeRepository nodes;
    private final NodeAccess access;
    private final AclEvaluator evaluator;
    private final AclService acl;

    public ShareService(AclRepository entries, NodeRepository nodes, NodeAccess access,
                        AclEvaluator evaluator, AclService acl) {
        this.entries = entries;
        this.nodes = nodes;
        this.access = access;
        this.evaluator = evaluator;
        this.acl = acl;
    }

    public List<Target> targets(SessionPrincipal me, UUID id, String q) {
        AclService.requireInteractive(me);
        Node node = acl.requireManage(me, id);
        if (node.getKind() != Node.Kind.DIR) {
            throw new BusinessException(ErrorCode.PARENT_NOT_DIRECTORY, HttpStatus.BAD_REQUEST, "目标不是目录");
        }
        return entries.findTargets(q == null ? "" : q.strip()).stream()
            .map(t -> new Target(t.getPrincipalType(), t.getPrincipalId(), t.getDisplayName())).toList();
    }

    public List<NodeDto> roots(SessionPrincipal me) {
        return entries.findDirectRoots(me.userId()).stream()
            .map(access::activeChain).filter(chain -> !chain.isEmpty())
            .flatMap(chain -> readable(me, chain.getFirst(), chain.subList(1, chain.size()),
                me.isAdmin(), true, true).stream())
            .sorted(Comparator.comparing(NodeDto::name).thenComparing(NodeDto::id)).toList();
    }

    public List<NodeDto> children(SessionPrincipal me, UUID parentId, UUID shareRootId) {
        var direct = entries.findDirectRoots(me.userId());
        var parents = requireReadableDirectory(me, parentId, shareRootId, direct);
        boolean writable = access.hasPermission(me, parents, 'w');
        // 父链已验证，仅列活动子项。先过滤，不为无权读取的节点构造 DTO。
        return nodes.findByParentIdAndTrashedAtIsNullOrderByNameAsc(parentId).stream()
            .flatMap(n -> readable(me, n, parents, writable, direct.contains(n.getId()), false).stream()).toList();
    }

    private List<Node> requireReadableDirectory(SessionPrincipal me, UUID id, UUID shareRootId, Set<UUID> direct) {
        var chain = access.requireActive(id);
        // 只有直接入口可以截短逐级读检查；每一级的 ACL 仍由完整祖先链计算。
        int last = chain.size() - 1;
        if (shareRootId != null) {
            if (!direct.contains(shareRootId)) throw forbidden();
            while (last >= 0 && !chain.get(last).getId().equals(shareRootId)) last--;
            if (last < 0) throw forbidden();
        }
        for (int i = last; i >= 0; i--) {
            if (!access.hasPermission(me, chain.subList(i, chain.size()), 'r')) throw forbidden();
        }
        if (chain.getFirst().getKind() != Node.Kind.DIR) {
            throw new BusinessException(ErrorCode.PARENT_NOT_DIRECTORY, HttpStatus.BAD_REQUEST, "目标不是目录");
        }
        return chain;
    }

    private BusinessException forbidden() {
        return new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "无权访问该节点");
    }

    private Optional<NodeDto> readable(SessionPrincipal me, Node n, List<Node> parents, boolean parentWritable,
                                       boolean direct, boolean hideParent) {
        var perms = evaluator.permissions(me, n, parents);
        if (!perms.contains('r')) return Optional.empty();
        return Optional.of(dto(n, hideParent, access.capabilities(me, n, parents, perms, parentWritable, direct)));
    }

    /** 创建、改名、恢复和回收站沿用同一能力输出；不向共享接收者返回入口的私人父 ID。 */
    public NodeDto describe(SessionPrincipal me, Node n) {
        if (n.getTrashedAt() != null) {
            return dto(n, false, access.trashCapabilities(me, n));
        }
        boolean direct = n.getKind() == Node.Kind.DIR && entries.findDirectRoots(me.userId()).contains(n.getId());
        var chain = access.requireActive(n.getId());
        var parents = chain.subList(1, chain.size());
        boolean writable = access.hasPermission(me, parents, 'w');
        var perms = evaluator.permissions(me, n, parents);
        return dto(n, direct, access.capabilities(me, n, parents, perms, writable, direct));
    }

    private NodeDto dto(Node n, boolean hideParent, Set<String> capabilities) {
        return new NodeDto(n.getId(), hideParent || n.getParent() == null ? null : n.getParent().getId(),
            n.getName(), n.getKind().name(), n.getSizeBytes(), n.getUpdatedAt(), n.getTrashedAt(),
            n.getOwner().getDisplayName(), capabilities);
    }
}
