package com.pnas.server.job;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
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

    public JobController(JobService jobs, AuditService audit) {
        this.jobs = jobs;
        this.audit = audit;
    }

    @GetMapping
    public List<Job> list(@AuthenticationPrincipal SessionPrincipal me,
                          @RequestParam(required = false) String state) {
        requireAdmin(me);
        return jobs.list(state);
    }

    @PostMapping("/{id}/retry")
    @Transactional
    public Job retry(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        requireAdmin(me);
        jobs.retry(id);
        audit.record(me.userId(), "JOB_RETRY", "JOB", id.toString(), Map.of());
        return jobs.get(id).orElseThrow();
    }

    @PostMapping("/{id}/cancel")
    @Transactional
    public Job cancel(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        requireAdmin(me);
        jobs.cancel(id);
        audit.record(me.userId(), "JOB_CANCEL", "JOB", id.toString(), Map.of());
        return jobs.get(id).orElseThrow();
    }

    private void requireAdmin(SessionPrincipal me) {
        if (!me.isAdmin()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "仅管理员可管理任务");
        }
    }
}
