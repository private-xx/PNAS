package com.pnas.server.notify;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.notify.domain.NotificationLevel;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/settings/webhook")
public class WebhookSettingsController {

    private final WebhookSettingsService settings;
    private final WebhookSender sender;
    private final AuditService audit;

    public WebhookSettingsController(WebhookSettingsService settings, WebhookSender sender, AuditService audit) {
        this.settings = settings;
        this.sender = sender;
        this.audit = audit;
    }

    @GetMapping
    public WebhookConfigView get(@AuthenticationPrincipal SessionPrincipal me) {
        requireAdmin(me);
        return settings.getView();
    }

    @PutMapping
    public WebhookConfigView update(@AuthenticationPrincipal SessionPrincipal me,
                                    @RequestBody WebhookSettingsService.UpdateWebhookInput input) {
        requireAdmin(me);
        return settings.update(me, input);
    }

    @PostMapping("/test")
    public WebhookSender.Result test(@AuthenticationPrincipal SessionPrincipal me) {
        requireAdmin(me);
        WebhookConfig config = settings.getConfig();
        if (config.url().isBlank()) {
            auditTest(me, false, null);
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "请先配置 Webhook URL");
        }

        var payload = new WebhookSender.Payload("test", UUID.randomUUID(), NotificationLevel.INFO, "WEBHOOK",
            "Webhook 测试通知", "这是一条测试通知", Instant.now().toString());
        WebhookSender.Result result = sender.send(config, payload, false);
        auditTest(me, result.ok(), result.statusCode());
        return result;
    }

    private void auditTest(SessionPrincipal me, boolean ok, Integer statusCode) {
        Map<String, Object> detail = new HashMap<>();
        detail.put("ok", ok);
        if (statusCode != null) detail.put("statusCode", statusCode);
        audit.record(me.userId(), "WEBHOOK_TEST", WebhookSettingsService.AUDIT_RESOURCE_TYPE,
            WebhookSettingsService.KEY, detail);
    }

    private static void requireAdmin(SessionPrincipal me) {
        if (me == null || !me.isAdmin()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "仅管理员可管理 Webhook");
        }
    }
}
