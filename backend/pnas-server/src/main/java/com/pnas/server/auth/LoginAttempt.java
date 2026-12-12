package com.pnas.server.auth;

import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Entity
@Table(name = "login_attempts")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class LoginAttempt {
    @EmbeddedId
    private LoginAttemptId id;
    private int failures;
    private int lockLevel;
    private Instant lockedUntil;
    private Instant updatedAt;

    boolean isLocked(Instant now) {
        return lockedUntil != null && lockedUntil.isAfter(now);
    }

    void recordFailure(Instant now, int threshold, List<Duration> backoff) {
        if (isLocked(now)) return;
        if (lockedUntil != null) {
            failures = 0;
            lockedUntil = null;
        }
        failures++;
        if (failures >= threshold) {
            lockLevel = Math.min(lockLevel + 1, backoff.size());
            lockedUntil = now.plus(backoff.get(lockLevel - 1));
        }
        updatedAt = now;
    }
}
