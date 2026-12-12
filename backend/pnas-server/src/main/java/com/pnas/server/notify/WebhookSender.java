package com.pnas.server.notify;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.notify.domain.NotificationLevel;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
public class WebhookSender {

    record Payload(String event, UUID id, NotificationLevel level, String category, String title, String body,
                   String createdAt) {}

    public record Result(boolean ok, Integer statusCode, String message) {}

    private final WebhookUrlValidator urls;
    private final ObjectMapper json;
    private final PnasProperties.Notify options;
    private final Duration timeout;
    private final HttpClient client;

    public WebhookSender(WebhookUrlValidator urls, ObjectMapper json, PnasProperties properties) {
        this.urls = urls;
        this.json = json;
        this.options = properties.notificationSettings();
        this.timeout = Duration.ofSeconds(options.webhookTimeoutSeconds());
        this.client = HttpClient.newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(ProxySelector.of(null))
            .build();
    }

    Result send(WebhookConfig config, Payload payload, boolean retry) {
        byte[] body;
        try {
            body = json.writeValueAsBytes(payload);
        } catch (JsonProcessingException e) {
            return new Result(false, null, "无法生成 Webhook 正文");
        }

        int remainingRetries = retry ? options.webhookMaxRetries() : 0;
        long backoffMillis = 500;
        try {
            while (true) {
                Result result;
                try {
                    int status = sendOnce(config, payload.event(), body);
                    if (status >= 200 && status < 300) {
                        return new Result(true, status, "Webhook 投递成功");
                    }
                    result = new Result(false, status, "Webhook 接收端返回 HTTP " + status);
                    if ((status < 500 || status >= 600) && status != 429) return result;
                } catch (IOException e) {
                    result = new Result(false, null, "无法连接 Webhook 接收端或请求超时");
                }

                if (remainingRetries == 0) return result;
                remainingRetries--;
                Thread.sleep(backoffMillis);
                backoffMillis = Math.min(2000, backoffMillis * 2);
            }
        } catch (BusinessException e) {
            return new Result(false, null, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, null, "Webhook 投递已中断");
        } catch (RuntimeException | GeneralSecurityException e) {
            return new Result(false, null, "Webhook 投递失败");
        }
    }

    private int sendOnce(WebhookConfig config, String event, byte[] body)
        throws IOException, InterruptedException, GeneralSecurityException {
        var uri = urls.validate(config.url(), options.webhookAllowPrivateAddresses());
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        var request = HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("Content-Type", "application/json; charset=utf-8")
            .header("User-Agent", "PNAS-Webhook/1.0")
            .header("X-PNAS-Event", event)
            .header("X-PNAS-Timestamp", timestamp)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (config.hasSecret()) {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(config.secret().getBytes(UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(UTF_8));
            request.header("X-PNAS-Signature", "sha256=" + HexFormat.of().formatHex(mac.doFinal(body)));
        }
        // 读取响应头后立即关闭流，避免等待上游传完响应正文。
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var responseBody = response.body()) {
            return response.statusCode();
        }
    }

    @PreDestroy
    void close() {
        client.shutdownNow();
    }
}
