package com.pnas.server.notify;

import com.pnas.server.notify.domain.Notification;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface NotificationRepository extends JpaRepository<Notification, UUID> {

    long countByUserIdAndReadAtIsNull(UUID userId);

    boolean existsByUserIdAndDedupeKeyAndCreatedAtGreaterThanEqual(UUID userId, String dedupeKey, Instant since);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Notification> findByIdAndUserId(UUID id, UUID userId);

    @Query(value = "select id from users where role = 'ADMIN' and status = 'ACTIVE' order by id", nativeQuery = true)
    List<UUID> findActiveAdminIds();

    @Query(value = """
        select 1 from pg_advisory_xact_lock(hashtextextended(:lockKey, 0))
        """, nativeQuery = true)
    int lockDedupeKey(@Param("lockKey") String lockKey);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
        update notifications set read_at = :now where user_id = :userId and read_at is null
        """, nativeQuery = true)
    int markAllRead(@Param("userId") UUID userId, @Param("now") Instant now);
}
