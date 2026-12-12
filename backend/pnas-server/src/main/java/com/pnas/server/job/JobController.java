package com.pnas.server.job;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.StorageScheduler;
import com.pnas.server.job.domain.Job;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 任务管理接口(FR-SYS-01):仅 ADMIN 可见/可操作。 */
@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {

    private final JobService jobs;
    private final AuditService audit;
    private final StorageScheduler storage;

    public JobController(JobService jobs, AuditService audit, StorageScheduler storage) {
        this.storage = storage;
        this.jobs = jobs;
        this.audit = audit;
    }

    @GetMapping
    public List<Job> list(@AuthenticationPrincipal SessionPrincipal me,
                          @RequestParam(required = false) String state) {
        requireAdmin(me);
        return jobs.list(state).stream().filter(j -> !maintenance(j) || me.sessionId() != null).toList();
    }

    @PostMapping("/{id}/retry")
    @Transactional
    public Job retry(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        requireAdmin(me);
        checkMaintenance(me, id, true);
        jobs.retry(id);
        audit.record(me.userId(), "JOB_RETRY", "JOB", id.toString(), Map.of());
        return jobs.get(id).orElseThrow();
    }

    @PostMapping("/{id}/cancel")
    @Transactional
    public Job cancel(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        requireAdmin(me);
        checkMaintenance(me, id, false);
        jobs.cancel(id);
        audit.record(me.userId(), "JOB_CANCEL", "JOB", id.toString(), Map.of());
        return jobs.get(id).orElseThrow();
    }

    private static boolean maintenance(Job job) {
        return "trash.expire".equals(job.getType()) || "storage.gc".equals(job.getType());
    }

    private void checkMaintenance(SessionPrincipal me, UUID id, boolean retry) {
        jobs.get(id).filter(JobController::maintenance).ifPresent(job -> {
            if (me.sessionId() == null) {
                throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "维护任务需要交互式会话");
            }
            if (retry) storage.checkRetry(job);
        });
    }

    private void requireAdmin(SessionPrincipal me) {
        if (!me.isAdmin()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "仅管理员可管理任务");
        }
    }
}
