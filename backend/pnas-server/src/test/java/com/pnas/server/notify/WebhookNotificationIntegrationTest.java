package com.pnas.server.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.notify.domain.NotificationLevel;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
class WebhookNotificationIntegrationTest extends AbstractIntegrationTest {

    private static final String SETTINGS = "/api/v1/admin/settings/webhook";
    private static final String SECRET = "测试-Webhook-secret";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;

    @BeforeEach
    void clearSettings() {
        jdbc.update("delete from app_settings where key = 'notify.webhook'");
    }

    @AfterEach
    void removeSettings() {
        jdbc.update("delete from app_settings where key = 'notify.webhook'");
    }

    @Test
    void onlyAdminsCanAccessWebhookRoutes() throws Exception {
        String username = "webhook-member-" + UUID.randomUUID();
        jdbc.update("insert into users (username, password_hash, role, status) values (?, ?, 'MEMBER', 'ACTIVE')",
            username, passwords.encode("member-password"));
        HttpHeaders member = login(mvc, username, "member-password");

        for (var request : new MockHttpServletRequestBuilder[]{get(SETTINGS),
            put(SETTINGS).contentType(APPLICATION_JSON).content("{}"), post(SETTINGS + "/test")}) {
            mvc.perform(request.headers(member)).andExpect(status().isForbidden());
        }
    }

    @Test
    void returnsSafeDefaultsAndRejectsLoopbackEvenIfRequestedByAdmin() throws Exception {
        HttpHeaders admin = login(mvc, "admin", "admin-secret");
        mvc.perform(get(SETTINGS).headers(admin))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(false))
            .andExpect(jsonPath("$.url").value(""))
            .andExpect(jsonPath("$.hasSecret").value(false))
            .andExpect(jsonPath("$.minLevel").value("WARN"))
            .andExpect(jsonPath("$.allowPrivateAddresses").value(false));

        mvc.perform(put(SETTINGS).headers(admin).contentType(APPLICATION_JSON).content("""
            {"enabled":true,"url":"http://127.0.0.1:8080","allowPrivateAddresses":true}
            """))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("bad_request"));
        mvc.perform(post(SETTINGS + "/test").headers(admin))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("bad_request"));
    }

    @Nested
    @DirtiesContext
    @TestPropertySource(properties = "pnas.notify.webhook-allow-private-addresses=true")
    class Delivery {
        @Autowired MockMvc deliveryMvc;
        @Autowired NotificationService notifications;
        @Autowired TransactionTemplate transaction;

        private final LinkedBlockingQueue<Received> received = new LinkedBlockingQueue<>();
        private HttpServer server;
        private HttpHeaders admin;
        private String baseUrl;
        private String category;

        @BeforeEach
        void setup() throws Exception {
            admin = login(deliveryMvc, "admin", "admin-secret");
            category = "WEBHOOK_" + UUID.randomUUID();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/ok", exchange -> respond(exchange, 200, null));
            server.createContext("/redirect", exchange -> respond(exchange, 302, baseUrl + "/ok"));
            server.createContext("/unavailable", exchange -> respond(exchange, 500, null));
            server.start();
        }

        @AfterEach
        void teardown() {
            if (server != null) server.stop(0);
            jdbc.update("delete from notifications where category = ?", category);
        }

        @Test
        void settingsPreserveAndClearSecretAndAuditWithoutRevealingIt() throws Exception {
            var priorAuditIds = jdbc.queryForList("""
                select id from audit_events where action in ('WEBHOOK_SETTINGS_UPDATE', 'WEBHOOK_TEST')
                """, UUID.class);
            assertThat(save("/ok", true, "WARN", SECRET).toString()).doesNotContain(SECRET);
            JsonNode settings = request(get(SETTINGS).headers(admin));
            assertThat(settings.get("hasSecret").asBoolean()).isTrue();
            assertThat(settings.get("allowPrivateAddresses").asBoolean()).isTrue();
            assertThat(settings.has("secret")).isFalse();
            assertThat(settings.toString()).doesNotContain(SECRET);

            assertThat(save("/ok", false, "CRITICAL", null).get("hasSecret").asBoolean()).isTrue();
            JsonNode result = request(post(SETTINGS + "/test").headers(admin));
            assertThat(result.get("ok").asBoolean()).isTrue();
            assertThat(result.get("statusCode").asInt()).isEqualTo(200);
            assertSigned(take(), "test");

            settings = save("/ok", false, null, "");
            assertThat(settings.get("hasSecret").asBoolean()).isFalse();
            assertThat(settings.get("minLevel").asText()).isEqualTo("CRITICAL");
            request(post(SETTINGS + "/test").headers(admin));
            assertThat(take().signature()).isNull();

            var events = jdbc.query("""
                select id, action, detail::text from audit_events
                where action in ('WEBHOOK_SETTINGS_UPDATE', 'WEBHOOK_TEST')
                """, (rs, row) -> new WebhookAudit(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)))
                .stream().filter(event -> !priorAuditIds.contains(event.id())).toList();
            assertThat(events).extracting(WebhookAudit::action).containsExactlyInAnyOrder(
                    "WEBHOOK_SETTINGS_UPDATE", "WEBHOOK_SETTINGS_UPDATE", "WEBHOOK_SETTINGS_UPDATE",
                    "WEBHOOK_TEST", "WEBHOOK_TEST");
            assertThat(events).extracting(WebhookAudit::detail)
                .allSatisfy(detail -> assertThat(detail).doesNotContain(SECRET));
            assertThat(jdbc.queryForObject("""
                select u.username from app_settings s join users u on u.id = s.updated_by
                where s.key = 'notify.webhook' and s.updated_at is not null
                """, String.class)).isEqualTo("admin");
        }

        @Test
        void signsTheExactNotificationBodyAfterCommitAndHonorsMinimumLevel() throws Exception {
            save("/ok", true, "WARN", SECRET);
            notifyAdmins(NotificationLevel.WARN);
            JsonNode body = assertSigned(take(), "notification");
            assertThat(body.get("level").asText()).isEqualTo("WARN");
            assertThat(body.get("category").asText()).isEqualTo(category);
            assertThat(body.get("title").asText()).isEqualTo("通知标题");
            assertThat(body.get("body").asText()).isEqualTo("正文");
            assertThat(Instant.parse(body.get("createdAt").asText())).isBeforeOrEqualTo(Instant.now());
            assertThat(jdbc.queryForObject("select count(*) from notifications where id = ?", Integer.class,
                UUID.fromString(body.get("id").asText()))).isEqualTo(1);

            save("/ok", true, "CRITICAL", null);
            notifyAdmins(NotificationLevel.WARN);
            notifyAdmins(NotificationLevel.CRITICAL);
            assertThat(assertSigned(take(), "notification").get("level").asText()).isEqualTo("CRITICAL");
            assertThat(received.poll(750, TimeUnit.MILLISECONDS)).isNull();
            assertThat(inAppCount()).isEqualTo(3);
        }

        @Test
        void doesNotDeliverWhenTheNotificationTransactionRollsBack() throws Exception {
            save("/ok", true, "WARN", null);
            transaction.executeWithoutResult(tx -> {
                notifyAdmins(NotificationLevel.WARN);
                tx.setRollbackOnly();
            });
            assertThat(received.poll(750, TimeUnit.MILLISECONDS)).isNull();
            assertThat(inAppCount()).isZero();
        }

        @Test
        void doesNotFollowOrRetryRedirectsAndKeepsTheInAppNotification() throws Exception {
            save("/redirect", true, "WARN", SECRET);
            notifyAdmins(NotificationLevel.WARN);
            assertThat(take().path()).isEqualTo("/redirect");
            assertThat(received.poll(750, TimeUnit.MILLISECONDS)).isNull();
            assertThat(inAppCount()).isEqualTo(1);
        }

        @Test
        void retriesTransientFailuresOnlyForAsynchronousDelivery() throws Exception {
            save("/unavailable", true, "WARN", SECRET);
            JsonNode result = request(post(SETTINGS + "/test").headers(admin));
            assertThat(result.get("ok").asBoolean()).isFalse();
            assertThat(result.get("statusCode").asInt()).isEqualTo(500);
            assertSigned(take(), "test");
            assertThat(received.poll(750, TimeUnit.MILLISECONDS)).isNull();

            notifyAdmins(NotificationLevel.WARN);
            for (int attempt = 0; attempt < 3; attempt++) {
                assertSigned(take(), "notification");
            }
            assertThat(received.poll(1250, TimeUnit.MILLISECONDS)).isNull();
            assertThat(inAppCount()).isEqualTo(1);
        }

        @Test
        void returnsNullStatusForConnectionFailureAndKeepsTheInAppNotification() throws Exception {
            save("/ok", true, "WARN", SECRET);
            server.stop(0);
            server = null;

            JsonNode result = request(post(SETTINGS + "/test").headers(admin));
            assertThat(result.get("ok").asBoolean()).isFalse();
            assertThat(result.get("statusCode").isNull()).isTrue();
            assertThat(result.toString()).doesNotContain(SECRET);

            notifyAdmins(NotificationLevel.WARN);
            assertThat(inAppCount()).isEqualTo(1);
        }

        private void notifyAdmins(NotificationLevel level) {
            notifications.notifyAdmins(level, category, "通知标题", "正文");
        }

        private int inAppCount() {
            return jdbc.queryForObject("select count(*) from notifications where category = ?", Integer.class,
                category);
        }

        private JsonNode save(String path, boolean enabled, String level, String secret) throws Exception {
            var input = json.createObjectNode().put("enabled", enabled).put("url", baseUrl + path);
            if (level != null) input.put("minLevel", level);
            if (secret != null) input.put("secret", secret);
            return request(put(SETTINGS).headers(admin).contentType(APPLICATION_JSON)
                .content(json.writeValueAsBytes(input)));
        }

        private JsonNode request(MockHttpServletRequestBuilder request) throws Exception {
            return json.readTree(deliveryMvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
        }

        private void respond(HttpExchange exchange, int statusCode, String location) throws IOException {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                Received request = new Received(exchange.getRequestURI().getPath(),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                    headers.getFirst("Content-Type"), headers.getFirst("User-Agent"),
                    headers.getFirst("X-PNAS-Event"), headers.getFirst("X-PNAS-Timestamp"),
                    headers.getFirst("X-PNAS-Signature"));
                if (location != null) exchange.getResponseHeaders().set("Location", location);
                exchange.sendResponseHeaders(statusCode, -1);
                received.add(request);
            }
        }

        private Received take() throws InterruptedException {
            Received request = received.poll(5, TimeUnit.SECONDS);
            assertThat(request).isNotNull();
            return request;
        }

        private JsonNode assertSigned(Received request, String event) throws Exception {
            assertThat(request.contentType()).isEqualTo("application/json; charset=utf-8");
            assertThat(request.userAgent()).isEqualTo("PNAS-Webhook/1.0");
            assertThat(request.event()).isEqualTo(event);
            assertThat(Long.parseLong(request.timestamp())).isPositive().isLessThanOrEqualTo(Instant.now().getEpochSecond());
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal((request.timestamp() + "." + request.body()).getBytes(StandardCharsets.UTF_8));
            assertThat(request.signature()).isEqualTo("sha256=" + HexFormat.of().formatHex(expected));
            JsonNode payload = json.readTree(request.body());
            assertThat(payload.get("event").asText()).isEqualTo(event);
            assertThat(payload.size()).isEqualTo(7);
            return payload;
        }
    }

    private HttpHeaders login(MockMvc target, String username, String password) throws Exception {
        var response = target.perform(post("/api/v1/auth/login").contentType(APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
            .andExpect(status().isOk()).andReturn().getResponse();
        var headers = new HttpHeaders();
        headers.set("Cookie", response.getHeader("Set-Cookie").split(";", 2)[0]);
        headers.set("X-CSRF", response.getHeader("X-CSRF-Token"));
        return headers;
    }

    private record Received(String path, String body, String contentType, String userAgent, String event,
                            String timestamp, String signature) {}

    private record WebhookAudit(UUID id, String action, String detail) {}
}
