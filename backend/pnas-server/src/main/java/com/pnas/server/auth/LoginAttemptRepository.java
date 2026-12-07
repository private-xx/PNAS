package com.pnas.server.auth;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface LoginAttemptRepository extends JpaRepository<LoginAttempt, LoginAttemptId> {
    @Modifying
    @Query(value = """
        insert into login_attempts (scope, key) values (:scope, :key)
        on conflict (scope, key) do nothing
        """, nativeQuery = true)
    void insertIfAbsent(@Param("scope") String scope, @Param("key") String key);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from LoginAttempt a where a.id = :id")
    Optional<LoginAttempt> findForUpdate(@Param("id") LoginAttemptId id);
}
