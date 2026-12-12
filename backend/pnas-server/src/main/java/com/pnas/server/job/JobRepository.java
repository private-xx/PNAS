package com.pnas.server.job;

import com.pnas.server.job.domain.Job;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface JobRepository extends JpaRepository<Job, UUID> {
    /** 领取到期任务:QUEUED(首次)与 FAILED(重试)都按 nextRunAt 调度。 */
    List<Job> findTop20ByStateInAndNextRunAtLessThanEqualOrderByPriorityDescNextRunAtAsc(
        Collection<String> states, Instant at);

    @Modifying
    @Transactional
    @Query("""
        update Job j set j.state = 'RUNNING', j.startedAt = :at, j.attempt = j.attempt + 1, j.error = null
        where j.id = :id and j.attempt = :previousAttempt and j.nextRunAt <= :at and j.state in ('QUEUED', 'FAILED')
        """)
    int claimDue(UUID id, int previousAttempt, Instant at);

    /** 仅探测维护任务。与领取时的会话锁互斥，不凭 started_at 猜测执行者是否存活。 */
    @Modifying
    @Transactional
    @Query(value = """
        update jobs set state='FAILED', error='维护任务执行中断', next_run_at=now()
        where type in ('trash.expire','storage.gc') and state='RUNNING'
            and pg_try_advisory_xact_lock(hashtextextended('pnas:maintenance-job:' || id, 0))
        """, nativeQuery = true)
    int recoverInterruptedMaintenance();

    @Query(value = """
        with held as (
            select pid, (classid::bigint << 32 | objid::bigint) as key from pg_locks
            where locktype='advisory' and database=(select oid from pg_database where datname=current_database())
              and granted and objsubid=1 and mode='ExclusiveLock' and pid in (:jobPid, :sourcePid)
        )
        select exists(select 1 from jobs j where j.id=:id and j.state='RUNNING' and j.attempt=:attempt
            and exists(select 1 from held where pid=:jobPid and key=hashtextextended('pnas:maintenance-job:' || j.id, 0))
            and exists(select 1 from held where pid=:jobPid and key=hashtextextended('pnas:gc-scan', 0))
            and exists(select 1 from held where pid=:sourcePid and key=hashtextextended('pnas:source-maintenance', 0)))
        """, nativeQuery = true)
    boolean holdsMaintenanceJob(UUID id, int attempt, int jobPid, int sourcePid);

    @Query(value = """
        select exists(select 1 from pg_locks where pid=:pid and locktype='advisory' and granted
            and database=(select oid from pg_database where datname=current_database())
            and objsubid=1 and mode='ExclusiveLock'
            and (classid::bigint << 32 | objid::bigint)=hashtextextended('pnas:maintenance-job:' || cast(:id as text), 0))
        """, nativeQuery = true)
    boolean holdsJobLock(UUID id, int pid);

    @Query(value = "select pg_try_advisory_xact_lock(hashtextextended('pnas:maintenance-job:' || cast(:id as text), 0))",
        nativeQuery = true)
    boolean tryRecoverLock(UUID id);

    @Query(value = """
        select exists (select 1 from jobs where type = :type and state in ('QUEUED', 'RUNNING')
            and payload ->> :payloadKey = :value)
        """, nativeQuery = true)
    boolean hasQueuedOrRunning(String type, String payloadKey, String value);

    boolean existsByTypeAndStateIn(String type, Collection<String> states);

    List<Job> findByStateOrderByNextRunAtAsc(String state);

    List<Job> findAllByOrderByNextRunAtDesc();
}
