package com.pnas.server.iam;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.domain.AclEntry;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** 节点 ACL 管理；权限判定与历史授权差异检查共用 AclEvaluator。 */
@Service
public class AclService {

    private static final Set<Character> VALID = Set.of('r', 'w', 'd', '-');

    /** 权限条目 DTO(接口层用;principalType = USER|GROUP)。 */
    public record EntryDto(String principalType, UUID principalId, String perms, Boolean inherit) {}

    private final AclRepository acls;
    private final NodeRepository nodes;
    private final GroupRepository groups;
    private final UserRepository users;
    private final AuditService audit;
    private final AclEvaluator evaluator;
    private final MutationLock lock;
    private final LegacyAccessGuard guard;

    public AclService(AclRepository acls, NodeRepository nodes,
                      GroupRepository groups, UserRepository users, AuditService audit,
                      AclEvaluator evaluator, MutationLock lock, LegacyAccessGuard guard) {
        this.acls = acls;
        this.nodes = nodes;
        this.groups = groups;
        this.users = users;
        this.audit = audit;
        this.evaluator = evaluator;
        this.lock = lock;
        this.guard = guard;
    }

    @Transactional(readOnly = true)
    public boolean hasPermission(SessionPrincipal me, UUID nodeId, char perm) {
        return evaluator.hasPermission(me, nodeId, perm);
    }

    @Transactional(readOnly = true)
    public boolean canManage(SessionPrincipal me, UUID nodeId) {
        if (me.isAdmin()) {
            return true;
        }
        return nodes.findById(nodeId)
            .map(n -> n.getOwner().getId().equals(me.userId()))
            .orElse(false);
    }

    @Transactional(readOnly = true)
    public List<EntryDto> listAcl(SessionPrincipal me, UUID nodeId) {
        requireManage(me, nodeId);
        return acls.findByNodeId(nodeId).stream()
            .map(e -> new EntryDto(e.getPrincipalType().name(), e.getPrincipalId(),
                e.getPerms(), e.isInherited()))
            .toList();
    }

    /** 整表替换某节点的 ACL(不做递归继承展开,继承由判定时沿父链实现)。 */
    @Transactional
    public List<EntryDto> setAcl(SessionPrincipal me, UUID nodeId, List<EntryDto> entries) {
        lock.acquire();
        requireManage(me, nodeId);
        if (entries == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "entries 不能为空");
        }
        Node node = nodes.findById(nodeId).orElseThrow(() -> new BusinessException(
            ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "节点不存在: " + nodeId));
        List<AclEntry> toSave = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (EntryDto dto : entries) {
            validate(dto);
            String key = parseType(dto.principalType()).name() + ":" + dto.principalId();
            if (!seen.add(key)) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                    "同一主体在本次请求中重复: " + key);
            }
            toSave.add(AclEntry.of(node, parseType(dto.principalType()), dto.principalId(),
                dto.perms(), dto.inherit() == null || dto.inherit()));
        }
        Set<UUID> userIds = new HashSet<>();
        Set<UUID> groupIds = new HashSet<>();
        Stream.concat(acls.findByNodeId(nodeId).stream(), toSave.stream()).forEach(entry -> {
            var ids = entry.getPrincipalType() == AclEntry.PrincipalType.USER ? userIds : groupIds;
            ids.add(entry.getPrincipalId());
        });
        if (!groupIds.isEmpty()) userIds.addAll(groups.findMemberIds(groupIds));
        guard.check(Set.of(nodeId), userIds, () -> {
            acls.deleteByNodeId(nodeId);
            acls.flush(); // 同一主体可再次出现，先释放 ux_acl 唯一键
            acls.saveAll(toSave);
        });
        audit.record(me.userId(), "ACL_UPDATE", "NODE", nodeId.toString(), Map.of("entryCount", toSave.size()));
        return listAcl(me, nodeId);
    }

    private void validate(EntryDto dto) {
        if (dto.perms() == null || dto.perms().isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "perms 不能为空");
        }
        for (char c : dto.perms().toCharArray()) {
            if (!VALID.contains(c)) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                    "非法权限字符: " + c + "(允许 r/w/d/-;管理权限 'a' 由 owner/ADMIN 隐含,不可授予)");
            }
        }
        var type = parseType(dto.principalType());
        boolean exists = type == AclEntry.PrincipalType.USER
            ? users.existsById(dto.principalId())
            : groups.existsById(dto.principalId());
        if (!exists) {
            throw new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND,
                "授权主体不存在: " + dto.principalId());
        }
    }

    private AclEntry.PrincipalType parseType(String raw) {
        try {
            return AclEntry.PrincipalType.valueOf(raw == null ? "" : raw.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                "principalType 必须是 USER 或 GROUP");
        }
    }

    private void requireManage(SessionPrincipal me, UUID nodeId) {
        if (!canManage(me, nodeId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "无权管理该节点的权限");
        }
    }
}
