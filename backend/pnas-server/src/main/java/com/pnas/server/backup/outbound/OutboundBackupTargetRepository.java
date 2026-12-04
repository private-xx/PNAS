package com.pnas.server.backup.outbound;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OutboundBackupTargetRepository extends JpaRepository<OutboundBackupTarget, UUID> {
    List<OutboundBackupTarget> findAllByOrderByNameAsc();

    Optional<OutboundBackupTarget> findByName(String name);

    @Query("select t.path from OutboundBackupTarget t where t.enabled = true")
    List<String> findEnabledPaths();

    @Query(value = """
        select * from outbound_backup_targets
        where enabled and (last_run_at is null or last_run_at + interval '1 hour' * interval_hours <= :now)
        order by name
        """, nativeQuery = true)
    List<OutboundBackupTarget> findDue(Instant now);

    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended('outbound-target-config', 0))",
        nativeQuery = true)
    int lockConfiguration();
}
