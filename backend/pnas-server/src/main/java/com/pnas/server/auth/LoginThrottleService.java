package com.pnas.server.auth;

import com.pnas.server.auth.LoginAttemptId.Scope;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

@Service
public class LoginThrottleService {
    private static final List<Duration> USER_BACKOFF =
        List.of(Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1));
    private static final List<Duration> IP_BACKOFF =
        List.of(Duration.ofMinutes(10), Duration.ofMinutes(30), Duration.ofHours(1));

    private final LoginAttemptRepository attempts;

    public LoginThrottleService(LoginAttemptRepository attempts) {
        this.attempts = attempts;
    }

    @Transactional(readOnly = true)
    public Scope lockedScope(String username, String ip) {
        Instant now = Instant.now();
        if (isLocked(userKey(username), now)) return Scope.USER;
        if (hasIp(ip) && isLocked(new LoginAttemptId(Scope.IP, ip), now)) return Scope.IP;
        return null;
    }

    /** 先提交计数，使认证异常或调用方的回滚不会丢失失败记录。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(String username, String ip) {
        recordFailure(userKey(username), 5, USER_BACKOFF);
        if (hasIp(ip)) recordFailure(new LoginAttemptId(Scope.IP, ip), 20, IP_BACKOFF);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean clearUserIfUnlocked(String username) {
        var attempt = attempts.findForUpdate(userKey(username)).orElse(null);
        if (attempt == null) return true;
        if (attempt.isLocked(Instant.now())) return false;
        attempts.delete(attempt);
        return true;
    }

    private boolean isLocked(LoginAttemptId id, Instant now) {
        return attempts.findById(id).map(attempt -> attempt.isLocked(now)).orElse(false);
    }

    private void recordFailure(LoginAttemptId id, int threshold, List<Duration> backoff) {
        LoginAttempt attempt = attempts.findForUpdate(id).orElse(null);
        // 成功登录可能在插入冲突和取锁之间清除该行。
        while (attempt == null) {
            attempts.insertIfAbsent(id.getScope().name(), id.getKey());
            attempt = attempts.findForUpdate(id).orElse(null);
        }
        attempt.recordFailure(Instant.now(), threshold, backoff);
    }

    private static LoginAttemptId userKey(String username) {
        return new LoginAttemptId(Scope.USER, username.strip().toLowerCase(Locale.ROOT));
    }

    private static boolean hasIp(String ip) {
        return ip != null && !ip.isBlank();
    }
}
