package com.pnas.server.notify;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.notify.domain.Notification;
import com.pnas.server.notify.domain.NotificationLevel;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class NotificationService {

    public record NotificationDto(UUID id, NotificationLevel level, String category, String title, String body,
                                  Instant readAt, Instant createdAt) {}

    public record Page(List<NotificationDto> items, String nextCursor) {}

    private record Cursor(Instant createdAt, UUID id) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((createdAt + "|" + id).getBytes(StandardCharsets.UTF_8));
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
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "无效的通知游标");
        }
    }

    private final NotificationRepository notifications;
    private final List<NotificationChannel> channels;
    private final EntityManager entityManager;

    public NotificationService(NotificationRepository notifications, List<NotificationChannel> channels,
                               EntityManager entityManager) {
        this.notifications = notifications;
        this.channels = channels;
        this.entityManager = entityManager;
    }

    @Transactional
    public NotificationDto notifyUser(UUID userId, NotificationLevel level, String category, String title, String body) {
        return dispatch(userId, level, category, title, body, null);
    }

    @Transactional
    public Optional<NotificationDto> notifyUserDeduped(UUID userId, NotificationLevel level, String category,
                                                    String title, String body, String dedupeKey, Duration cooldown) {
        return dispatchDeduped(userId, level, category, title, body, dedupeKey, cooldown);
    }

    @Transactional
    public void notifyAdmins(NotificationLevel level, String category, String title, String body) {
        for (UUID userId : notifications.findActiveAdminIds()) {
            dispatch(userId, level, category, title, body, null);
        }
    }

    @Transactional
    public void notifyAdminsDeduped(NotificationLevel level, String category, String title, String body,
                                   String dedupeKey, Duration cooldown) {
        for (UUID userId : notifications.findActiveAdminIds()) {
            dispatchDeduped(userId, level, category, title, body, dedupeKey, cooldown);
        }
    }

    private Optional<NotificationDto> dispatchDeduped(UUID userId, NotificationLevel level, String category,
                                                     String title, String body, String dedupeKey, Duration cooldown) {
        if (dedupeKey == null || dedupeKey.isBlank()) {
            return Optional.of(dispatch(userId, level, category, title, body, null));
        }
        if (cooldown != null && !cooldown.isZero() && !cooldown.isNegative()) {
            // 在事务内串行判重与写入，避免两个并发告警同时通过冷却检查。
            notifications.lockDedupeKey("notifications:" + userId + ":" + dedupeKey);
            if (notifications.existsByUserIdAndDedupeKeyAndCreatedAtGreaterThanEqual(
                userId, dedupeKey, Instant.now().minus(cooldown))) {
                return Optional.empty();
            }
        }
        return Optional.of(dispatch(userId, level, category, title, body, dedupeKey));
    }

    private NotificationDto dispatch(UUID userId, NotificationLevel level, String category, String title,
                                     String body, String dedupeKey) {
        Notification notification = new Notification(userId, level, category, title, body, dedupeKey);
        for (NotificationChannel channel : channels) {
            channel.dispatch(notification);
        }
        return toDto(notification);
    }

    @Transactional(readOnly = true)
    public Page list(UUID userId, boolean unreadOnly, String cursor, int limit) {
        int cap = Math.clamp(limit, 1, 200);
        Cursor after = cursor == null || cursor.isEmpty() ? null : Cursor.decode(cursor);

        var sql = new StringBuilder("select * from notifications where user_id = :userId");
        if (unreadOnly) sql.append(" and read_at is null");
        if (after != null) sql.append(" and (created_at, id) < (:cursorAt, :cursorId)");
        sql.append(" order by created_at desc, id desc");

        var query = entityManager.unwrap(Session.class).createNativeQuery(sql.toString(), Notification.class)
            .setParameter("userId", userId)
            .setMaxResults(cap + 1);
        if (after != null) {
            query.setParameter("cursorAt", after.createdAt());
            query.setParameter("cursorId", after.id());
        }

        List<Notification> rows = query.getResultList();
        if (rows.size() <= cap) {
            return new Page(rows.stream().map(NotificationService::toDto).toList(), null);
        }
        Notification last = rows.get(cap - 1);
        return new Page(rows.subList(0, cap).stream().map(NotificationService::toDto).toList(),
            new Cursor(last.getCreatedAt(), last.getId()).encode());
    }

    @Transactional(readOnly = true)
    public long unreadCount(UUID userId) {
        return notifications.countByUserIdAndReadAtIsNull(userId);
    }

    @Transactional
    public NotificationDto markRead(UUID userId, UUID id) {
        Notification notification = notifications.findByIdAndUserId(id, userId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "通知不存在"));
        notification.markRead(Instant.now());
        return toDto(notification);
    }

    @Transactional
    public int markAllRead(UUID userId) {
        return notifications.markAllRead(userId, Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    private static NotificationDto toDto(Notification notification) {
        return new NotificationDto(notification.getId(), notification.getLevel(), notification.getCategory(),
            notification.getTitle(), notification.getBody(), notification.getReadAt(), notification.getCreatedAt());
    }
}
