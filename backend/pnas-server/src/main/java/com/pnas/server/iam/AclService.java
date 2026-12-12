package com.pnas.server.iam;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.backup.BackupPathPolicy;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.NodeAccess;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.domain.AclEntry;
import com.pnas.server.iam.domain.User;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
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
    private final NodeAccess access;
    private final ObjectMapper json;
    private final GroupRepository groups;
    private final UserRepository users;
    private final AuditService audit;
    private final BackupPathPolicy backups;
    private final MutationLock lock;
    private final LegacyAccessGuard guard;

    public AclService(AclRepository acls, NodeAccess access, ObjectMapper json,
                      GroupRepository groups, UserRepository users, AuditService audit,
                      BackupPathPolicy backups, MutationLock lock, LegacyAccessGuard guard) {
        this.acls = acls;
        this.access = access;
        this.json = json;
        this.groups = groups;
        this.users = users;
        this.audit = audit;
        this.backups = backups;
        this.lock = lock;
        this.guard = guard;
    }

    @Transactional(readOnly = true)
    public boolean hasPermission(SessionPrincipal me, UUID nodeId, char perm) {
        return access.hasPermission(me, nodeId, perm);
    }

    @Transactional(readOnly = true)
    public boolean canManage(SessionPrincipal me, UUID nodeId) {
        var chain = access.activeChain(nodeId);
        return !chain.isEmpty() && manages(me, chain.getFirst());
    }

    private boolean manages(SessionPrincipal me, Node node) {
        return me.isAdmin() || node.getOwner().getId().equals(me.userId());
    }

    @Transactional(readOnly = true)
    public List<EntryDto> listAcl(SessionPrincipal me, UUID nodeId) {
        requireManage(me, nodeId);
        return sorted(acls.findByNodeId(nodeId));
    }

    private List<EntryDto> sorted(List<AclEntry> entries) {
        return entries.stream()
            .map(e -> new EntryDto(e.getPrincipalType().name(), e.getPrincipalId(), e.getPerms(), e.isInherited()))
            .sorted(Comparator.comparing(EntryDto::principalType).thenComparing(e -> e.principalId().toString()))
            .toList();
    }

    String etag(List<EntryDto> sorted) {
        try {
            return '"' + Sha256.hex(json.writeValueAsBytes(sorted)) + '"';
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法序列化 ACL", ex);
        }
    }

    /** 整表替换某节点的 ACL(不做递归继承展开,继承由判定时沿父链实现)。 */
    @Transactional
    public List<EntryDto> setAcl(SessionPrincipal me, UUID nodeId, List<EntryDto> entries) {
        return setAcl(me, nodeId, entries, null);
    }

    @Transactional
    public List<EntryDto> setAcl(SessionPrincipal me, UUID nodeId, List<EntryDto> entries, String ifMatch) {
        lock.acquire();
        Node node = requireManage(me, nodeId);
        var previous = acls.findByNodeId(nodeId);
        var current = sorted(previous);
        if (ifMatch != null && !etag(current).equals(ifMatch)) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.PRECONDITION_FAILED, "授权已改变，请重新加载");
        }
        if (entries == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "entries 不能为空");
        }
        users.lockStatusUpdates(); // 用户状态检查与停用串行
        var existing = Set.copyOf(current);
        boolean protectedPath = backups.classify(nodeId) != BackupPathPolicy.Zone.ORDINARY;
        List<AclEntry> toSave = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (EntryDto dto : entries) {
            var type = validate(dto, existing);
            boolean inherit = !Boolean.FALSE.equals(dto.inherit());
            if (protectedPath && (dto.perms().contains("w") || dto.perms().contains("d"))
                    && !existing.contains(new EntryDto(type.name(), dto.principalId(), dto.perms(), inherit))) {
                throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "备份区仅允许只读共享");
            }
            String key = type.name() + ":" + dto.principalId();
            if (!seen.add(key)) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                    "同一主体在本次请求中重复: " + key);
            }
            toSave.add(AclEntry.of(node, type, dto.principalId(),
                dto.perms(), inherit));
        }
        Set<UUID> userIds = new HashSet<>();
        Set<UUID> groupIds = new HashSet<>();
        Stream.concat(previous.stream(), toSave.stream()).forEach(entry -> {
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
        return sorted(toSave);
    }

    private AclEntry.PrincipalType validate(EntryDto dto, Set<EntryDto> existing) {
        if (dto == null || dto.principalId() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "授权主体不能为空");
        }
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
        if (type == AclEntry.PrincipalType.USER) {
            User user = users.findById(dto.principalId()).orElseThrow(() ->
                new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "授权主体不存在"));
            var normalized = new EntryDto(type.name(), dto.principalId(), dto.perms(), !Boolean.FALSE.equals(dto.inherit()));
            if (user.getStatus() != User.Status.ACTIVE && !existing.contains(normalized)) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "不能向停用账号新增或修改授权");
            }
        } else if (!groups.existsById(dto.principalId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "授权主体不存在");
        }
        return type;
    }

    private AclEntry.PrincipalType parseType(String raw) {
        try {
            return AclEntry.PrincipalType.valueOf(raw == null ? "" : raw.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                "principalType 必须是 USER 或 GROUP");
        }
    }

    static void requireInteractive(SessionPrincipal me) {
        if (me == null || me.sessionId() == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "请使用交互式会话管理授权");
        }
    }

    Node requireManage(SessionPrincipal me, UUID nodeId) {
        Node node = access.requireActive(nodeId).getFirst();
        if (!manages(me, node)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "无权管理该节点的权限");
        }
        return node;
    }
}
