package com.pnas.server.auth;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.LoginAttemptId.Scope;
import com.pnas.server.auth.domain.ServerSession;
import com.pnas.server.common.RequestContext;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.User;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 登录、登出与个人会话管理。 */
@Service
public class AuthService {
    private static final Duration TTL = Duration.ofDays(30);

    public record SessionDto(UUID id, String clientIp, String userAgent, Instant createdAt,
                             Instant lastSeenAt, Instant expiresAt, boolean current) {}

    private record SessionCreation(String credentials, String rejectionReason) {}

    private final UserRepository users;
    private final ServerSessionRepository sessions;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final LoginThrottleService throttle;
    private final TransactionTemplate transaction;
    private final SecureRandom random = new SecureRandom();
    /** 用于用户名不存在时也执行一次哈希比对,消除用户名枚举的时序差异。 */
    private final String timingGuardHash;

    public AuthService(UserRepository users, ServerSessionRepository sessions, PasswordEncoder encoder,
                       AuditService audit, LoginThrottleService throttle, TransactionTemplate transaction) {
        this.users = users;
        this.sessions = sessions;
        this.encoder = encoder;
        this.audit = audit;
        this.throttle = throttle;
        this.transaction = transaction;
        this.timingGuardHash = encoder.encode("timing-guard-not-a-real-password");
    }

    public String createSession(String username, String rawPassword, String userAgent) {
        String name = username == null ? "" : username.trim();
        String ip = RequestContext.clientIp();
        Scope locked = throttle.lockedScope(name, ip);
        User user = users.findByUsername(name).orElse(null);
        if (locked != null) throw lockedLogin(user, name, locked == Scope.USER ? "ACCOUNT_LOCKED" : "IP_LOCKED");

        boolean ok = encoder.matches(rawPassword == null ? "" : rawPassword,
            user != null ? user.getPasswordHash() : timingGuardHash);
        if (user == null || !ok) {
            throttle.recordFailure(name, ip);
            auditLoginFailure(user, name, user == null ? "USER_NOT_FOUND" : "INVALID_PASSWORD");
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS,
                HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }

        // 签发时再锁定并读取用户状态，与管理员禁用串行。失败登录不占用外层连接。
        SessionCreation result = transaction.execute(status -> issueSession(user.getId(), name, ip, userAgent));
        if ("ACCOUNT_DISABLED".equals(result.rejectionReason())) {
            auditLoginFailure(user, name, "ACCOUNT_DISABLED");
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "账号已被禁用");
        }
        if (result.rejectionReason() != null) throw lockedLogin(user, name, result.rejectionReason());
        return result.credentials();
    }

    private SessionCreation issueSession(UUID userId, String username, String ip, String userAgent) {
        User user = users.findForUpdateByIdAndStatus(userId, User.Status.ACTIVE).orElse(null);
        if (user == null) return new SessionCreation(null, "ACCOUNT_DISABLED");
        if (!throttle.clearUserIfUnlocked(username)) return new SessionCreation(null, "ACCOUNT_LOCKED");

        String token = randomToken();
        String csrf = randomToken();
        var session = ServerSession.create(user, sha(token), sha(csrf), Instant.now(), TTL, ip, userAgent);
        sessions.save(session);
        audit.record(userId, "AUTH_LOGIN_SUCCESS", "SESSION", session.getId().toString(),
            Map.of("username", user.getUsername()));
        return new SessionCreation(token + "|" + csrf, null);
    }

    @Transactional(readOnly = true)
    public List<SessionDto> listSessions(SessionPrincipal me) {
        return sessions.findByUserIdAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(
            me.userId(), Instant.now()).stream().map(s -> new SessionDto(s.getId(), s.getClientIp(),
                s.getUserAgent(), s.getCreatedAt(), s.getLastSeenAt(), s.getExpiresAt(),
                s.getId().equals(me.sessionId()))).toList();
    }

    @Transactional
    public void revokeSession(SessionPrincipal me, UUID id) {
        if (sessions.revokeOwned(id, me.userId(), Instant.now()) > 0) {
            audit.record(me.userId(), "SESSION_REVOKE", "SESSION", id.toString(), Map.of());
        } else if (!sessions.existsByIdAndUserId(id, me.userId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "会话不存在");
        }
    }

    @Transactional
    public int revokeOtherSessions(SessionPrincipal me) {
        int revoked = sessions.revokeOthers(me.userId(), me.sessionId(), Instant.now());
        audit.record(me.userId(), "SESSION_REVOKE_OTHERS", "SESSION", me.sessionId().toString(),
            Map.of("revoked", revoked));
        return revoked;
    }

    @Transactional
    public void logout(UUID sessionId) {
        sessions.findById(sessionId).ifPresent(s -> {
            UUID userId = s.getUser().getId();
            if (sessions.revokeOwned(sessionId, userId, Instant.now()) > 0) {
                audit.record(userId, "AUTH_LOGOUT", "SESSION", sessionId.toString(), Map.of());
            }
        });
    }

    private BusinessException lockedLogin(User user, String name, String reason) {
        auditLoginFailure(user, name, reason);
        return new BusinessException(ErrorCode.ACCOUNT_LOCKED, HttpStatus.TOO_MANY_REQUESTS,
            "登录失败次数过多，请稍后重试");
    }

    private void auditLoginFailure(User user, String name, String reason) {
        audit.recordAlways(user == null ? null : user.getId(), "AUTH_LOGIN_FAILED", "USER", name,
            Map.of("username", name, "reason", reason));
    }

    private String randomToken() {
        byte[] b = new byte[32];
        random.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    /** sha256(hex) —— 供会话令牌哈希与 CSRF 哈希使用(与 web 层过滤器实现一致)。 */
    static String sha(String value) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
