package com.pnas.server.backup.scrub;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/backup/scrub")
public class ScrubController {
    private final ScrubService scrub;

    ScrubController(ScrubService scrub) {
        this.scrub = scrub;
    }

    @PostMapping("/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, UUID> run(@AuthenticationPrincipal SessionPrincipal me) {
        requireAdmin(me);
        return Map.of("jobId", scrub.enqueueRun(me));
    }

    @GetMapping("/runs")
    public List<ScrubRun> runs(@AuthenticationPrincipal SessionPrincipal me,
                              @RequestParam(defaultValue = "50") int limit) {
        requireAdmin(me);
        return scrub.listRuns(limit);
    }

    private static void requireAdmin(SessionPrincipal me) {
        if (me == null || !me.isAdmin()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "仅管理员可管理完整性巡检");
        }
    }
}
