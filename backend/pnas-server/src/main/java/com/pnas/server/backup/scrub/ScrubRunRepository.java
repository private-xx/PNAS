package com.pnas.server.backup.scrub;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ScrubRunRepository extends JpaRepository<ScrubRun, UUID> {
    List<ScrubRun> findByOrderByStartedAtDescIdDesc(Pageable page);

    Optional<ScrubRun> findFirstByOrderByStartedAtDescIdDesc();

    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended('backup-scrub:enqueue', 0))",
        nativeQuery = true)
    int lockEnqueue();

    @Query(value = "select pg_try_advisory_xact_lock(hashtextextended('backup-scrub:global', 0))",
        nativeQuery = true)
    boolean tryLockExecution();
}
