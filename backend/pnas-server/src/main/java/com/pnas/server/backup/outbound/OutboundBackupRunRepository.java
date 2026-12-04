package com.pnas.server.backup.outbound;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.UUID;

public interface OutboundBackupRunRepository extends JpaRepository<OutboundBackupRun, UUID> {
    List<OutboundBackupRun> findByTargetIdOrderByStartedAtDescIdDesc(UUID targetId, Pageable page);

    @Query(value = """
        select distinct on (target_id) * from outbound_backup_runs
        order by target_id, started_at desc, id desc
        """, nativeQuery = true)
    List<OutboundBackupRun> findLatestByTarget();
}
