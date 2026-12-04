package com.pnas.server.audit;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.domain.AuditEvent;
import com.pnas.server.common.RequestContext;
import com.pnas.server.common.error.BusinessException;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class AuditService {

    public record AuditEventDto(UUID id, Instant at, UUID actorId, String actorUsername,
                                String action, String resourceType, String resourceId, String ip,
                                Map<String, Object> detail) {}

    public record Page(List<AuditEventDto> items, String nextCursor) {}

    private record Cursor(Instant at, UUID id) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((at + "|" + id).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String value) {
            try {
                String raw = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
                int separator = raw.indexOf('|');
                if (separator >= 0) {
                    Cursor cursor = new Cursor(Instant.parse(raw.substring(0, separator)),
                        UUID.fromString(raw.substring(separator + 1)));
                    if (cursor.encode().equals(value)) return cursor;
                }
            } catch (IllegalArgumentException | DateTimeParseException e) {
                // 统一返回无效游标。
            }
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "无效的审计游标");
        }
    }

    private final AuditEventRepository events;
    private final EntityManager entityManager;

    public AuditService(AuditEventRepository events, EntityManager entityManager) {
        this.events = events;
        this.entityManager = entityManager;
    }

    @Transactional
    public void record(UUID actorId, String action, String resourceType, String resourceId,
                       Map<String, Object> detail) {
        append(actorId, action, resourceType, resourceId, detail);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordAlways(UUID actorId, String action, String resourceType, String resourceId,
                             Map<String, Object> detail) {
        append(actorId, action, resourceType, resourceId, detail);
    }

    private void append(UUID actorId, String action, String resourceType, String resourceId,
                        Map<String, Object> detail) {
        events.save(new AuditEvent(actorId, action, resourceType, resourceId, RequestContext.clientIp(), detail));
    }

    @Transactional(readOnly = true)
    public Page query(UUID actorId, String action, Instant from, Instant to, String cursor, int limit) {
        int cap = Math.clamp(limit, 1, 200);
        var sql = new StringBuilder("""
            select a.id, a.at, a.actor_id, u.username, a.action, a.resource_type, a.resource_id, a.ip, a.detail
            from audit_events a left join users u on u.id = a.actor_id
            where 1 = 1
            """);
        Map<String, Object> params = new HashMap<>();
        if (actorId != null) {
            sql.append(" and a.actor_id = :actorId");
            params.put("actorId", actorId);
        }
        if (action != null) {
            sql.append(" and a.action = :action");
            params.put("action", action);
        }
        if (from != null) {
            sql.append(" and a.at >= :fromAt");
            params.put("fromAt", from);
        }
        if (to != null) {
            sql.append(" and a.at <= :toAt");
            params.put("toAt", to);
        }
        if (cursor != null) {
            Cursor after = Cursor.decode(cursor);
            sql.append(" and (a.at, a.id) < (:cursorAt, :cursorId)");
            params.put("cursorAt", after.at());
            params.put("cursorId", after.id());
        }
        sql.append(" order by a.at desc, a.id desc limit :capPlusOne");
        params.put("capPlusOne", cap + 1);

        var query = entityManager.unwrap(Session.class).createNativeQuery(sql.toString(), Object[].class)
            .addScalar("id", UUID.class)
            .addScalar("at", Instant.class)
            .addScalar("actor_id", UUID.class)
            .addScalar("username", String.class)
            .addScalar("action", String.class)
            .addScalar("resource_type", String.class)
            .addScalar("resource_id", String.class)
            .addScalar("ip", String.class)
            .addAttributeResult("detail", AuditEvent.class, "detail")
            .setTupleTransformer((row, aliases) -> toDto(row));
        params.forEach(query::setParameter);
        List<AuditEventDto> rows = query.getResultList();
        if (rows.size() <= cap) return new Page(rows, null);

        AuditEventDto last = rows.get(cap - 1);
        return new Page(List.copyOf(rows.subList(0, cap)), new Cursor(last.at(), last.id()).encode());
    }

    @SuppressWarnings("unchecked") // detail 由 AuditEvent 的 Map JSON 映射读取。
    private static AuditEventDto toDto(Object[] row) {
        return new AuditEventDto((UUID) row[0], (Instant) row[1], (UUID) row[2], (String) row[3],
            (String) row[4], (String) row[5], (String) row[6], (String) row[7], (Map<String, Object>) row[8]);
    }
}
