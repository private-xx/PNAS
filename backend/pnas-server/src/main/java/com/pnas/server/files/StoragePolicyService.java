package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class StoragePolicyService {
    private final JdbcTemplate jdbc;
    private final MutationLock lock;
    private final AuditService audit;

    public record Policy(int retentionDays, boolean trashEnabled, boolean gcEnabled) {
        public Policy {
            validateDays(retentionDays);
        }
    }

    static void validateDays(int days) {
        if (days < 1 || days > 3650) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "保留期须为 1 至 3650 天");
        }
    }

    static void requireAdmin(SessionPrincipal me) {
        if (me == null || !me.isAdmin() || me.sessionId() == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "仅管理员交互会话可管理存储");
        }
    }

    public record Snapshot(Policy policy, Instant updatedAt) {
        public String etag() {
            String data = policy.retentionDays() + ":" + policy.trashEnabled() + ":" + policy.gcEnabled() + ":" + updatedAt;
            return '"' + Sha256.hex(data.getBytes(StandardCharsets.UTF_8)) + '"';
        }
    }

    public Policy get() {
        return snapshot().policy();
    }

    public Snapshot snapshot() {
        return jdbc.query("""
            select (value->>'retentionDays')::int, value->'trashEnabled'='true'::jsonb, value->'gcEnabled'='true'::jsonb, updated_at
            from app_settings where key='storage.policy'
            """, rs -> rs.next() ? new Snapshot(new Policy(rs.getInt(1), rs.getBoolean(2), rs.getBoolean(3)),
                rs.getTimestamp(4).toInstant()) : new Snapshot(new Policy(30, false, false), null));
    }

    @Transactional
    public Snapshot put(SessionPrincipal me, Policy policy, String ifMatch) {
        requireAdmin(me);
        // 与每树复核串行化，开关更新提交后不会再按旧策略清除下一棵树。
        lock.acquire();
        if (!snapshot().etag().equals(ifMatch)) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.PRECONDITION_FAILED, "存储策略已变化，请重载策略并重新核对");
        }
        jdbc.update("""
            insert into app_settings(key,value,updated_by) values ('storage.policy',
                jsonb_build_object('retentionDays',?,'trashEnabled',?,'gcEnabled',?),?)
            on conflict (key) do update set value=excluded.value, updated_by=excluded.updated_by, updated_at=now()
            """, policy.retentionDays(), policy.trashEnabled(), policy.gcEnabled(), me.userId());
        audit.record(me.userId(), "STORAGE_POLICY", "APP_SETTING", "storage.policy", Map.of(
            "retentionDays", policy.retentionDays(), "trashEnabled", policy.trashEnabled(), "gcEnabled", policy.gcEnabled()));
        return snapshot();
    }
}
