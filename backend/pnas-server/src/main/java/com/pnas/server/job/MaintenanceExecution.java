package com.pnas.server.job;

import com.pnas.server.audit.AuditService;
import com.pnas.server.job.domain.Job;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** 维护任务会话锁跨事务；资格复核和受保护的写入必须在同一短事务内。 */
@Service
@RequiredArgsConstructor
public class MaintenanceExecution {
    private final JobRepository jobs;
    private final EntityManager em;
    private final AuditService audit;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Job claim(Job due, Instant now, int pid) {
        if (jobs.claimDue(due.getId(), due.getAttempt(), now) != 1) return null;
        // due 可能早于一次失败和人工重试。批量更新也不会刷新一级缓存。
        Job current = em.find(Job.class, due.getId());
        em.refresh(current);
        em.detach(current);
        current.setMaintenancePid(pid);
        if (!jobs.holdsJobLock(current.getId(), pid)) throw lost();
        return current;
    }

    private Job lockRun(Job job) {
        Job row = em.find(Job.class, job.getId());
        if (row == null) return null;
        em.refresh(row, LockModeType.PESSIMISTIC_WRITE);
        // retry 会归零 attempt，不能仅凭它辨认旧执行者。领取时间取数据库回读的精度。
        return Job.RUNNING.equals(row.getState()) && row.getType().equals(job.getType())
            && row.getAttempt() == job.getAttempt() && job.getStartedAt() != null
            && job.getStartedAt().equals(row.getStartedAt()) ? row : null;
    }

    private IllegalStateException lost() {
        return new IllegalStateException("维护任务执行资格已失效");
    }

    @Transactional
    public void require(Job job) {
        if (lockRun(job) == null || !jobs.holdsJobLock(job.getId(), job.getMaintenancePid())) throw lost();
    }

    @Transactional
    public void summary(Job job, UUID actor, String action, Map<String, Object> result) {
        require(job);
        audit.record(actor, action, "JOB", job.getId().toString(), result);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finish(Job job) {
        Job row = lockRun(job);
        if (row == null) return;
        if (!jobs.holdsJobLock(job.getId(), job.getMaintenancePid())) {
            // 不接纳失锁执行者的任何结果。仅在确认无接管者时，按中断恢复语义重新排队。
            if (jobs.tryRecoverLock(job.getId())) {
                row.setState(Job.FAILED);
                row.setError("维护任务执行中断");
                row.setNextRunAt(Instant.now());
            }
            return;
        }
        row.setState(job.getState());
        row.setError(job.getError());
        row.setFinishedAt(job.getFinishedAt());
        row.setNextRunAt(job.getNextRunAt());
        // GC 失败时库内最后一次已提交批次可能比内存更新，不能回写旧累计量。
        if (Job.SUCCESS.equals(job.getState()) || !"storage.gc".equals(job.getType())) row.setResult(job.getResult());
    }
}
