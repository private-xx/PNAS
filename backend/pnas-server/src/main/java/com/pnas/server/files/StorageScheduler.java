package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.StorageGcHandler;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.job.JobService;
import com.pnas.server.job.domain.Job;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class StorageScheduler {
    private final JobService jobs;
    private final MutationLock lock;
    private final StoragePolicyService policies;
    private final AuditService audit;
    private final JdbcTemplate jdbc;

    @Component
    @RequiredArgsConstructor
    @ConditionalOnProperty(name = "pnas.jobs.scheduler-enabled", havingValue = "true", matchIfMissing = true)
    static class Daily {
        private final StorageScheduler scheduler;

        @Scheduled(cron = "0 0 3 * * *", zone = "UTC")
        void tick() {
            scheduler.daily();
        }
    }

    @Transactional
    public void daily() {
        lock.acquire();
        var policy = policies.get();
        enqueue(TrashExpiryHandler.TYPE, null, !policy.trashEnabled(), null);
        enqueue(StorageGcHandler.TYPE, null, !policy.gcEnabled(), null);
    }

    @Transactional
    public UUID request(SessionPrincipal me, String type, boolean preview, Integer trial) {
        StoragePolicyService.requireAdmin(me);
        lock.acquire();
        return enqueue("GC".equals(type) ? StorageGcHandler.TYPE : TrashExpiryHandler.TYPE,
            me.userId(), preview, trial);
    }

    /** 重试在任务控制器事务中排队，也必须遵守相同的开关与去重约束。 */
    @Transactional
    public void checkRetry(Job job) {
        lock.acquire();
        if (!TrashExpiryHandler.TYPE.equals(job.getType()) && !StorageGcHandler.TYPE.equals(job.getType())) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "维护任务尚未注册");
        }
        boolean preview = !Boolean.FALSE.equals(job.getPayload().get("dryRun"));
        Integer trial = (Integer) job.getPayload().get("retentionDays");
        if (checkAndFindPending(job.getType(), preview, trial, job.getId()).isPresent()) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "相同维护任务正在排队或执行");
        }
    }

    /** 持锁查询及入队；待重试也算在途。不同的试算不能共用结果。 */
    private Optional<UUID> checkAndFindPending(String type, boolean preview, Integer trial, UUID exclude) {
        boolean gc = StorageGcHandler.TYPE.equals(type);
        if (trial != null && (gc || !preview)) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "不允许试算该维护任务");
        }
        if (!preview && !(gc ? policies.get().gcEnabled() : policies.get().trashEnabled())) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "不允许按该策略执行实删");
        }
        return jdbc.queryForList("""
            select id from jobs where type=? and state in ('QUEUED','RUNNING','FAILED') and id is distinct from ?
              and coalesce(payload->>'dryRun','true')=? and (payload->>'retentionDays') is not distinct from ?
            order by next_run_at limit 1
            """, UUID.class, type, exclude, Boolean.toString(preview), trial == null ? null : trial.toString())
            .stream().findFirst();
    }

    private UUID enqueue(String type, UUID actor, boolean preview, Integer trial) {
        var pending = checkAndFindPending(type, preview, trial, null);
        if (pending.isPresent()) return pending.get();
        Map<String, Object> payload = new HashMap<>();
        payload.put("dryRun", preview);
        if (trial != null) payload.put("retentionDays", trial);
        if (actor != null) payload.put("actorId", actor.toString());
        UUID id = jobs.enqueue(type, payload);
        audit.record(actor, "STORAGE_MAINTENANCE", "JOB", id.toString(), payload);
        return id;
    }
}
