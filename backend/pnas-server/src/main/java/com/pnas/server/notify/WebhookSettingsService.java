package com.pnas.server.notify;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.notify.domain.NotificationLevel;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;

@Service
public class WebhookSettingsService {

    static final String KEY = "notify.webhook";
    static final String AUDIT_RESOURCE_TYPE = "APP_SETTING";

    public record UpdateWebhookInput(boolean enabled, String url, String secret, NotificationLevel minLevel) {
        @Override
        public String toString() {
            return "UpdateWebhookInput[enabled=" + enabled + ", minLevel=" + minLevel + "]";
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuditService audit;
    private final WebhookUrlValidator urls;
    private final boolean allowPrivateAddresses;

    public WebhookSettingsService(JdbcTemplate jdbc, ObjectMapper json, AuditService audit,
                                  WebhookUrlValidator urls, PnasProperties properties) {
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
        this.urls = urls;
        this.allowPrivateAddresses = properties.notificationSettings().webhookAllowPrivateAddresses();
    }

    WebhookConfig getConfig() {
        return jdbc.query("select value from app_settings where key = ?",
            rs -> rs.next() ? readConfig(rs.getString(1)) : WebhookConfig.DEFAULT, KEY);
    }

    public WebhookConfigView getView() {
        return toView(getConfig());
    }

    @Transactional
    public WebhookConfigView update(SessionPrincipal me, UpdateWebhookInput input) {
        String url = input.url() == null ? "" : input.url();
        if (input.enabled() || !url.isEmpty()) {
            urls.validate(url, allowPrivateAddresses);
        }

        String secret = input.secret();
        if (secret != null && (secret.indexOf(0) >= 0 || !UTF_8.newEncoder().canEncode(secret))) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "Webhook 密钥包含无效字符");
        }

        var changes = json.createObjectNode().put("enabled", input.enabled()).put("url", url);
        if (secret != null) changes.put("secret", secret);
        if (input.minLevel() != null) changes.put("minLevel", input.minLevel().name());

        String changeJson = changes.toString();
        String updated;
        try {
            // 在冲突行上合并本次字段，保留并发更新后的密钥及阈值。
            updated = jdbc.queryForObject("""
                insert into app_settings (key, value, updated_by, updated_at)
                values (?, cast(? as jsonb) || cast(? as jsonb), ?, now())
                on conflict (key) do update
                set value = app_settings.value || cast(? as jsonb),
                    updated_by = excluded.updated_by, updated_at = excluded.updated_at
                returning value
                """, String.class, KEY, json.valueToTree(WebhookConfig.DEFAULT).toString(),
                changeJson, me.userId(), changeJson);
        } catch (DataAccessException e) {
            // PostgreSQL 的 JSON 错误可能附带参数片段。
            throw new IllegalStateException("无法保存 Webhook 配置");
        }

        WebhookConfig config = readConfig(updated);
        audit.record(me.userId(), "WEBHOOK_SETTINGS_UPDATE", AUDIT_RESOURCE_TYPE, KEY, Map.of(
            "enabled", config.enabled(), "hasSecret", config.hasSecret(), "minLevel", config.minLevel().name()));
        return toView(config);
    }

    private WebhookConfigView toView(WebhookConfig config) {
        return new WebhookConfigView(config.enabled(), config.url(), config.hasSecret(), config.minLevel(),
            allowPrivateAddresses);
    }

    private WebhookConfig readConfig(String value) {
        try {
            return json.readValue(value, WebhookConfig.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取 Webhook 配置");
        }
    }
}
