package com.pnas.server.auth;

import com.pnas.server.auth.domain.ServerSession;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ServerSessionRepository extends JpaRepository<ServerSession, UUID> {
    /**
     * 按 token 哈希查会话,并 join fetch 关联用户。
     *
     * <p>会话的 {@code user} 是 LAZY 关联;安全过滤器在事务外(无 OSIV,
     * {@code spring.jpa.open-in-view=false})调用本方法后需读取 {@code user.getId()},
     * 必须在此处 fetch join 以避免 LazyInitializationException。</p>
     */
    @Query("select s from ServerSession s join fetch s.user where s.tokenHash = :tokenHash")
    Optional<ServerSession> findByTokenHash(@Param("tokenHash") String tokenHash);

    List<ServerSession> findByUserIdAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(
        UUID userId, Instant now);

    boolean existsByIdAndUserId(UUID id, UUID userId);

    @Transactional
    @Modifying
    @Query("""
        update ServerSession s set s.lastSeenAt = :now
        where s.id = :id and s.revokedAt is null
            and (s.lastSeenAt is null or s.lastSeenAt < :cutoff)
        """)
    int touch(@Param("id") UUID id, @Param("now") Instant now, @Param("cutoff") Instant cutoff);

    @Modifying
    @Query("""
        update ServerSession s set s.revokedAt = :now
        where s.id = :id and s.user.id = :userId and s.revokedAt is null
        """)
    int revokeOwned(@Param("id") UUID id, @Param("userId") UUID userId, @Param("now") Instant now);

    @Modifying
    @Query("""
        update ServerSession s set s.revokedAt = :now
        where s.user.id = :userId and s.id != :currentId and s.revokedAt is null and s.expiresAt > :now
        """)
    int revokeOthers(@Param("userId") UUID userId, @Param("currentId") UUID currentId,
                     @Param("now") Instant now);

    void deleteByUserId(UUID userId);
}
