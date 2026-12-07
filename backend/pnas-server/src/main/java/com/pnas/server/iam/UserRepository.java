package com.pnas.server.iam;

import com.pnas.server.iam.domain.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UserRepository extends JpaRepository<User, UUID> {
    Optional<User> findByUsername(String username);
    boolean existsByUsername(String username);
    List<User> findAllByOrderByCreatedAtDesc();
    long countByRoleAndStatus(User.Role role, User.Status status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> findForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<User> findForUpdateByIdAndStatus(UUID id, User.Status status);

    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended('iam:user-status', 0))", nativeQuery = true)
    int lockStatusUpdates();
}
