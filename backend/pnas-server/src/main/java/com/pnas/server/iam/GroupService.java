package com.pnas.server.iam;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.iam.domain.AclEntry;
import com.pnas.server.iam.domain.Group;
import com.pnas.server.iam.domain.User;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 组管理(FR-AUTH-05):组是 ACL 的授权主体之一。 */
@Service
public class GroupService {

    public record MemberDto(UUID id, String username) {}
    public record GroupDto(UUID id, String name, List<MemberDto> members) {}

    private final GroupRepository groups;
    private final UserRepository users;
    private final AclRepository acls;
    private final MutationLock lock;
    private final LegacyAccessGuard guard;

    public GroupService(GroupRepository groups, UserRepository users, AclRepository acls,
                        MutationLock lock, LegacyAccessGuard guard) {
        this.groups = groups;
        this.users = users;
        this.acls = acls;
        this.lock = lock;
        this.guard = guard;
    }

    @Transactional(readOnly = true)
    public List<GroupDto> list() {
        return groups.findAll().stream().map(this::toDto).toList();
    }

    @Transactional
    public GroupDto create(String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "组名不能为空");
        }
        if (groups.existsByName(clean)) {
            throw new BusinessException(ErrorCode.NAME_CONFLICT, HttpStatus.CONFLICT, "组已存在: " + clean);
        }
        return toDto(groups.save(Group.create(clean)));
    }

    @Transactional
    public GroupDto addMember(UUID groupId, UUID userId) {
        lock.acquire();
        Group g = requireGroup(groupId);
        User u = users.findById(userId).orElseThrow(() -> new BusinessException(
            ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "用户不存在: " + userId));
        guard.check(acls.findGroupNodeIds(groupId), Set.of(userId), () -> g.getUsers().add(u));
        return toDto(g);
    }

    @Transactional
    public GroupDto removeMember(UUID groupId, UUID userId) {
        lock.acquire();
        Group g = requireGroup(groupId);
        guard.check(acls.findGroupNodeIds(groupId), Set.of(userId),
            () -> g.getUsers().removeIf(u -> u.getId().equals(userId)));
        return toDto(g);
    }

    /** 重命名组。 */
    @Transactional
    public GroupDto rename(UUID groupId, String name) {
        Group g = requireGroup(groupId);
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "组名不能为空");
        }
        groups.findByName(clean)
            .filter(other -> !other.getId().equals(groupId))
            .ifPresent(other -> {
                throw new BusinessException(ErrorCode.NAME_CONFLICT, HttpStatus.CONFLICT,
                    "组已存在: " + clean);
            });
        g.rename(clean);
        return toDto(groups.save(g));
    }

    /** 删除组,同时清理以该组为主体的 ACL 条目,避免悬挂授权。 */
    @Transactional
    public void delete(UUID groupId) {
        lock.acquire();
        Group g = requireGroup(groupId);
        guard.check(acls.findGroupNodeIds(groupId), groups.findMemberIds(Set.of(groupId)), () -> {
            acls.deleteByPrincipalTypeAndPrincipalId(AclEntry.PrincipalType.GROUP, groupId);
            groups.delete(g);
        });
    }

    private Group requireGroup(UUID groupId) {
        return groups.findById(groupId).orElseThrow(() -> new BusinessException(
            ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "组不存在: " + groupId));
    }

    private GroupDto toDto(Group g) {
        return new GroupDto(g.getId(), g.getName(),
            g.getUsers().stream().map(u -> new MemberDto(u.getId(), u.getUsername())).toList());
    }
}
