package com.pnas.server.iam;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.iam.domain.User;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 用户管理与管理员引导。 */
@Service
public class UserService {
    public record UserDto(UUID id, String username, String displayName, User.Role role, User.Status status,
                          Instant createdAt, long activeSessionCount) {}

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final PnasProperties props;
    private final AuditService audit;
    private final JdbcTemplate jdbc;

    public UserService(UserRepository users, PasswordEncoder encoder, PnasProperties props,
                       AuditService audit, JdbcTemplate jdbc) {
        this.users = users;
        this.encoder = encoder;
        this.props = props;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    @Transactional
    public void bootstrapAdmin() {
        String admin = props.bootstrap().adminUsername();
        String pass = props.bootstrap().adminPassword();
        if (admin == null || admin.isBlank() || pass == null || pass.isBlank()) return;
        if (users.existsByUsername(admin)) return;
        users.save(User.create(admin, "管理员", encoder.encode(pass), User.Role.ADMIN));
    }

    @Transactional
    public User createMember(String username, String displayName, String rawPassword) {
        String name = username == null ? "" : username.trim();
        if (name.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "用户名不能为空");
        }
        // 先归一化再查重,否则 " admin" 会绕过检查并在唯一约束上炸出 500
        if (users.existsByUsername(name)) {
            throw new BusinessException(ErrorCode.USERNAME_TAKEN, HttpStatus.CONFLICT, "用户名已存在");
        }
        if (rawPassword == null || rawPassword.length() < 8) {
            throw new BusinessException(ErrorCode.WEAK_PASSWORD, HttpStatus.BAD_REQUEST, "密码至少 8 位");
        }
        String shown = (displayName == null || displayName.isBlank()) ? name : displayName.trim();
        return users.save(User.create(name, shown,
            encoder.encode(rawPassword), User.Role.MEMBER));
    }

    @Transactional(readOnly = true)
    public List<UserDto> list() {
        return jdbc.query("""
            select u.id, u.username, u.display_name, u.role, u.status, u.created_at,
                (select count(*) from http_sessions s where s.user_id = u.id
                    and s.revoked_at is null and s.expires_at > now()) as active_session_count
            from users u order by u.created_at asc, u.id asc
            """, (rs, row) -> new UserDto(rs.getObject("id", UUID.class), rs.getString("username"),
                rs.getString("display_name"), User.Role.valueOf(rs.getString("role")),
                User.Status.valueOf(rs.getString("status")),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(), rs.getLong("active_session_count")));
    }

    @Transactional
    public void updateStatus(UUID actorId, UUID userId, User.Status newStatus) {
        if (newStatus == User.Status.DISABLED && userId.equals(actorId)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "不能禁用自己的账号");
        }
        // 串行化状态变更，使最后一位活跃管理员的校验与状态写入处于同一事务。
        users.lockStatusUpdates();
        User user = lockUser(userId);
        User.Status oldStatus = user.getStatus();
        if (oldStatus == newStatus) return;
        if (newStatus == User.Status.DISABLED) {
            if (user.getRole() == User.Role.ADMIN && users.countByRoleAndStatus(User.Role.ADMIN, User.Status.ACTIVE) <= 1) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "不能禁用最后一位启用的管理员");
            }
            revokeActiveSessions(userId);
            jdbc.update("update devices set revoked_at = now() where user_id = ? and revoked_at is null", userId);
        }
        user.setStatus(newStatus);
        audit.record(actorId, "USER_STATUS_UPDATE", "USER", userId.toString(),
            Map.of("username", user.getUsername(), "oldStatus", oldStatus.name(), "newStatus", newStatus.name()));
    }

    @Transactional
    public int revokeSessions(UUID actorId, UUID userId) {
        User user = lockUser(userId);
        int revoked = revokeActiveSessions(userId);
        audit.record(actorId, "ADMIN_SESSION_REVOKE", "USER", userId.toString(),
            Map.of("username", user.getUsername(), "revoked", revoked));
        return revoked;
    }

    private User lockUser(UUID userId) {
        return users.findForUpdate(userId).orElseThrow(() ->
            new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "用户不存在"));
    }

    private int revokeActiveSessions(UUID userId) {
        return jdbc.update("""
            update http_sessions set revoked_at = now()
            where user_id = ? and revoked_at is null and expires_at > now()
            """, userId);
    }
}
