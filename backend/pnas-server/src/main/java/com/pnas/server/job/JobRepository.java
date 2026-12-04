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

    @Query(value = """
        select exists (select 1 from jobs where type = :type and state in ('QUEUED', 'RUNNING')
            and payload ->> :payloadKey = :value)
        """, nativeQuery = true)
    boolean hasQueuedOrRunning(String type, String payloadKey, String value);

    boolean existsByTypeAndStateIn(String type, Collection<String> states);

    List<Job> findByStateOrderByNextRunAtAsc(String state);

    List<Job> findAllByOrderByNextRunAtDesc();
}
