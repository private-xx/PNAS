package com.pnas.server.backup.outbound;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.iam.domain.User;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/backup/outbound/targets")
public class OutboundBackupController {
    private final OutboundBackupService backup;

    OutboundBackupController(OutboundBackupService backup) {
        this.backup = backup;
    }

    @GetMapping
    public List<OutboundBackupService.TargetDto> list(@AuthenticationPrincipal SessionPrincipal me) {
        requireAdmin(me);
        return backup.listTargets();
    }

    @PostMapping
    public OutboundBackupService.TargetDto create(@AuthenticationPrincipal SessionPrincipal me,
                                                  @RequestBody OutboundBackupService.TargetInput input) {
        requireAdmin(me);
        return backup.create(me, input);
    }

    @PatchMapping("/{id}")
    public OutboundBackupService.TargetDto update(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                                                  @RequestBody OutboundBackupService.TargetInput input) {
        requireAdmin(me);
        return backup.update(me, id, input);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        requireAdmin(me);
        backup.delete(me, id);
    }

    @PostMapping("/{id}/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, UUID> run(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        requireAdmin(me);
        return Map.of("jobId", backup.enqueueRun(me, id));
    }

    @GetMapping("/{id}/runs")
    public List<OutboundBackupRun> runs(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                                        @RequestParam(defaultValue = "50") int limit) {
        requireAdmin(me);
        return backup.listRuns(id, limit);
    }

    private static void requireAdmin(SessionPrincipal me) {
        if (me == null || me.role() != User.Role.ADMIN) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "仅管理员可管理出站备份");
        }
    }
}
