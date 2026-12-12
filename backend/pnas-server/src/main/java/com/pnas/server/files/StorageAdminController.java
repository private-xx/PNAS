package com.pnas.server.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.StoragePolicyService.Policy;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/storage")
@RequiredArgsConstructor
public class StorageAdminController {
    private final StoragePolicyService policies;
    private final StorageScheduler scheduler;

    @GetMapping("/policy")
    public ResponseEntity<Policy> get(@AuthenticationPrincipal SessionPrincipal me) {
        StoragePolicyService.requireAdmin(me);
        return response(policies.snapshot());
    }

    @PutMapping("/policy")
    public ResponseEntity<Policy> put(@AuthenticationPrincipal SessionPrincipal me, @RequestBody JsonNode body,
                                      @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        StoragePolicyService.requireAdmin(me);
        var policy = new Policy(days(body), flag(body, "trashEnabled"), flag(body, "gcEnabled"));
        return response(policies.put(me, policy, ifMatch));
    }

    private ResponseEntity<Policy> response(StoragePolicyService.Snapshot snapshot) {
        return ResponseEntity.ok().eTag(snapshot.etag()).body(snapshot.policy());
    }

    @PostMapping("/maintenance")
    public Map<String, UUID> maintain(@AuthenticationPrincipal SessionPrincipal me, @RequestBody JsonNode body) {
        StoragePolicyService.requireAdmin(me);
        String type = body.path("type").asText();
        boolean preview = !body.has("dryRun") || flag(body, "dryRun");
        Integer trial = body.has("retentionDays") ? days(body) : null;
        if (trial != null && (!preview || !"TRASH".equals(type))) throw invalid();
        if (!"GC".equals(type) && !"TRASH".equals(type)) throw invalid();
        return Map.of("jobId", scheduler.request(me, type, preview, trial));
    }

    // 不允许 JSON 的 0、空字符串等被自动转换为 false，意外触发实删。
    private static boolean flag(JsonNode body, String key) {
        if (!body.path(key).isBoolean()) throw invalid();
        return body.get(key).booleanValue();
    }

    private static int days(JsonNode body) {
        JsonNode days = body.path("retentionDays");
        if (!days.isIntegralNumber() || !days.canConvertToInt()) throw invalid();
        StoragePolicyService.validateDays(days.intValue());
        return days.intValue();
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "存储策略或维护参数无效");
    }
}
