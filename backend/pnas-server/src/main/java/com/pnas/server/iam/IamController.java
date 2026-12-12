package com.pnas.server.iam;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.iam.domain.User;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** IAM API:用户管理(仅 ADMIN)。 */
@RestController
@RequestMapping("/api/v1/users")
public class IamController {
    private final UserService users;
    private final AuditService audit;

    public IamController(UserService users, AuditService audit) {
        this.users = users;
        this.audit = audit;
    }

    public record CreateUser(String username, String displayName, String password) {}
    public record ChangeStatus(String status) {}

    @PostMapping
    @Transactional
    public Map<String, Object> create(@AuthenticationPrincipal SessionPrincipal me,
                                      @RequestBody CreateUser req) {
        requireAdmin(me);
        User u = users.createMember(req.username(), req.displayName(), req.password());
        audit.record(me.userId(), "USER_CREATE", "USER", u.getId().toString(),
            Map.of("username", u.getUsername(), "role", u.getRole().name()));
        return Map.of("id", u.getId(), "username", u.getUsername(), "role", u.getRole().name());
    }

    @GetMapping
    public List<UserService.UserDto> list(@AuthenticationPrincipal SessionPrincipal me) {
        requireAdmin(me);
        return users.list();
    }

    @PatchMapping("/{id}")
    public UserService.UserDto update(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                                      @RequestBody Map<String, Object> req) {
        requireAdmin(me);
        if (!Set.of("displayName", "role").containsAll(req.keySet())
                || !req.values().stream().allMatch(String.class::isInstance)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "仅支持字符串字段 displayName、role");
        }
        User.Role role = switch ((String) req.get("role")) {
            case null -> null;
            case "ADMIN" -> User.Role.ADMIN;
            case "MEMBER" -> User.Role.MEMBER;
            default -> throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "role 仅支持 ADMIN/MEMBER");
        };
        return users.update(me.userId(), id, (String) req.get("displayName"), role);
    }

    @PatchMapping("/{id}/status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateStatus(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                             @RequestBody ChangeStatus req) {
        requireAdmin(me);
        User.Status status = switch (req.status()) {
            case "ACTIVE" -> User.Status.ACTIVE;
            case "DISABLED" -> User.Status.DISABLED;
            case null, default -> throw new BusinessException(
                ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "status 仅支持 ACTIVE/DISABLED");
        };
        users.updateStatus(me.userId(), id, status);
    }

    @PostMapping("/{id}/revoke-sessions")
    public Map<String, Integer> revokeSessions(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        requireAdmin(me);
        return Map.of("revoked", users.revokeSessions(me.userId(), id));
    }

    private static void requireAdmin(SessionPrincipal me) {
        if (me == null || !me.isAdmin() || me.sessionId() == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "仅管理员可管理用户");
        }
    }
}
