package com.pnas.server.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.notify.domain.Notification;
import com.pnas.server.notify.domain.NotificationLevel;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
@Import(NotificationApiIntegrationTest.ChannelConfiguration.class)
class NotificationApiIntegrationTest extends AbstractIntegrationTest {

    private static final String NOTIFICATIONS = "/api/v1/notifications";
    private static final String PASSWORD = "notify-secret";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired NotificationService notifications;
    @Autowired List<DeliveryProbe> additionalChannels;

    private record Account(UUID id, HttpHeaders headers) {}

    @Test
    void requiresAuthenticationForEveryEndpoint() throws Exception {
        for (var request : List.of(get(NOTIFICATIONS), get(NOTIFICATIONS + "/unread-count"),
            post(NOTIFICATIONS + "/{id}/read", UUID.randomUUID()), post(NOTIFICATIONS + "/read-all"))) {
            mvc.perform(request).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void usersCanOnlyListAndMarkTheirOwnNotifications() throws Exception {
        Account owner = member();
        Account other = member();
        UUID ownerNotice = seed(owner.id());
        UUID otherNotice = seed(other.id());

        mvc.perform(get(NOTIFICATIONS).headers(other.headers()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(1))
            .andExpect(jsonPath("$.items[0].id").value(otherNotice.toString()));
        for (UUID id : List.of(ownerNotice, UUID.randomUUID())) {
            mvc.perform(post(NOTIFICATIONS + "/{id}/read", id).headers(other.headers()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));
        }
        mvc.perform(post(NOTIFICATIONS + "/read-all").headers(other.headers()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.updated").value(1));
        mvc.perform(get(NOTIFICATIONS + "/unread-count").headers(owner.headers()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.unreadCount").value(1));
    }

    @Test
    void unreadFiltersAndCountFollowIdempotentReadOperations() throws Exception {
        Account account = member();
        UUID first = seed(account.id());
        UUID second = seed(account.id());
        var readFirst = post(NOTIFICATIONS + "/{id}/read", first).headers(account.headers());

        mvc.perform(get(NOTIFICATIONS + "/unread-count").headers(account.headers()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.unreadCount").value(2));

        JsonNode marked = request(readFirst);
        assertThat(marked.path("id").asText()).isEqualTo(first.toString());
        assertThat(marked.path("readAt").isTextual()).isTrue();
        assertThat(request(readFirst)).isEqualTo(marked);
        mvc.perform(get(NOTIFICATIONS).headers(account.headers()).param("unreadOnly", "true"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(1))
            .andExpect(jsonPath("$.items[0].id").value(second.toString()))
            .andExpect(jsonPath("$.items[0].readAt").value((Object) null));
        mvc.perform(get(NOTIFICATIONS).headers(account.headers()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(2));
        mvc.perform(get(NOTIFICATIONS + "/unread-count").headers(account.headers()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.unreadCount").value(1));

        for (int updated : List.of(1, 0)) {
            mvc.perform(post(NOTIFICATIONS + "/read-all").headers(account.headers()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updated").value(updated));
        }
        mvc.perform(get(NOTIFICATIONS + "/unread-count").headers(account.headers()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.unreadCount").value(0));
    }

    @Test
    void cursorPaginatesWithoutDuplicatesAtEqualTimestamps() throws Exception {
        Account account = member();
        OffsetDateTime tied = OffsetDateTime.parse("2026-12-04T10:00:00.123456Z");
        UUID newest = UUID.randomUUID();
        UUID high = UUID.fromString("ffffffff-ef89-4fc3-bae0-fb73a6255689");
        UUID low = UUID.fromString("7fffffff-0ba6-4d53-942a-518554d5ba63");
        UUID oldest = UUID.randomUUID();
        seed(account.id(), high, tied);
        seed(account.id(), low, tied);
        seed(account.id(), newest, tied.plusSeconds(1));
        seed(account.id(), oldest, tied.minusSeconds(1));

        List<String> seen = new ArrayList<>();
        String cursor = "";
        for (int pageNo = 0; pageNo < 4; pageNo++) {
            JsonNode page = request(get(NOTIFICATIONS).headers(account.headers())
                .param("unreadOnly", "true").param("limit", "0").param("cursor", cursor));
            assertThat(page.path("items")).hasSize(1);
            seen.add(page.path("items").get(0).path("id").asText());
            cursor = page.path("nextCursor").asText(null);
            if (pageNo < 3) assertThat(cursor).isNotBlank();
        }
        assertThat(cursor).isNull();
        assertThat(seen).containsExactly(newest.toString(), high.toString(), low.toString(), oldest.toString());
    }

    @Test
    void usesDefaultAndMaximumPageSizes() throws Exception {
        Account account = member();
        jdbc.update("""
            insert into notifications (user_id, level, category, title)
            select ?, 'INFO', 'TEST', 'New notification' from generate_series(1, 201)
            """, account.id());
        var firstPage = get(NOTIFICATIONS).headers(account.headers());
        assertThat(request(firstPage).path("items")).hasSize(50);
        assertThat(request(firstPage.param("limit", "201")).path("items")).hasSize(200);
    }

    @Test
    void rejectsMalformedCursors() throws Exception {
        Account account = member();
        UUID id = UUID.randomUUID();
        for (String cursor : List.of("!", encode("not-an-instant|" + id),
            encode("2026-12-04T10:00:00Z|1-2-3-4-5"))) {
            mvc.perform(get(NOTIFICATIONS).headers(account.headers()).param("cursor", cursor))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("bad_request"));
        }
    }

    @Test
    void adminBroadcastsOnlyReachActiveAdmins() {
        UUID active = insertUser("notify-" + UUID.randomUUID(), "unused", "ADMIN", "ACTIVE");
        UUID disabled = insertUser("notify-" + UUID.randomUUID(), "unused", "ADMIN", "DISABLED");
        UUID member = insertUser("notify-" + UUID.randomUUID(), "unused", "MEMBER", "ACTIVE");
        UUID bootstrap = jdbc.queryForObject("select id from users where username = 'admin'", UUID.class);
        String category = "TEST_" + UUID.randomUUID();
        try {
            notifications.notifyAdmins(NotificationLevel.WARN, category, "Backup failed", "");
            for (int i = 0; i < 2; i++) {
                notifications.notifyAdminsDeduped(NotificationLevel.CRITICAL, category,
                    "Corruption found", "Test detail", "scrub", Duration.ofHours(1));
            }

            assertThat(jdbc.queryForList("select user_id from notifications where category = ?", UUID.class, category))
                .containsExactlyInAnyOrder(active, bootstrap, active, bootstrap);
            assertThat(additionalChannels).hasSize(2).allSatisfy(channel -> {
                var recipients = channel.delivered.stream()
                    .filter(notification -> category.equals(notification.getCategory()))
                    .map(Notification::getUserId)
                    .toList();
                assertThat(recipients).containsExactlyInAnyOrder(active, bootstrap, active, bootstrap);
            });
        } finally {
            jdbc.update("delete from notifications where category = ?", category);
            jdbc.update("delete from users where id in (?, ?, ?)", active, disabled, member);
        }
    }

    @Test
    void dedupeIsScopedToUserAndKeyAndSkipsOnlyWithinCooldown() throws Exception {
        Account first = member();
        Account second = member();
        Duration cooldown = Duration.ofHours(1);
        var sent = notifications.notifyUserDeduped(first.id(), NotificationLevel.WARN, "TEST",
            "Backup failed", null, "target-a", cooldown).orElseThrow();
        assertThat(sent.body()).isEmpty();
        assertThat(notifications.notifyUserDeduped(first.id(), NotificationLevel.WARN, "TEST",
            "Backup failed again", "", "target-a", cooldown)).isEmpty();
        assertThat(notifications.notifyUserDeduped(first.id(), NotificationLevel.WARN, "TEST",
            "Another target failed", "", "target-b", cooldown)).isPresent();
        assertThat(notifications.notifyUserDeduped(second.id(), NotificationLevel.WARN, "TEST",
            "Backup failed", "", "target-a", cooldown)).isPresent();

        jdbc.update("update notifications set created_at = now() - interval '2 hours' where id = ?", sent.id());
        assertThat(notifications.notifyUserDeduped(first.id(), NotificationLevel.WARN, "TEST",
            "Backup failed after cooldown", "", "target-a", cooldown)).isPresent();
        assertThat(notifications.notifyUserDeduped(first.id(), NotificationLevel.WARN, "TEST",
            "Force delivery", "", "target-a", Duration.ZERO)).isPresent();
        for (int i = 0; i < 2; i++) {
            assertThat(notifications.notifyUserDeduped(first.id(), NotificationLevel.INFO, "TEST",
                "No key", "", "", cooldown)).isPresent();
        }
        var direct = notifications.notifyUser(first.id(), NotificationLevel.INFO, "TEST", "Direct notice", "Details");
        assertThat(direct.readAt()).isNull();
        assertThat(direct.createdAt().getNano() % 1_000).isZero();
        assertThat(notifications.unreadCount(first.id())).isEqualTo(7);
    }

    @Test
    void concurrentNotificationsWithSameKeyAreDeliveredOnce() throws Exception {
        UUID userId = member().id();
        var start = new CyclicBarrier(2);
        Callable<Boolean> send = () -> {
            start.await(5, TimeUnit.SECONDS);
            return notifications.notifyUserDeduped(userId, NotificationLevel.WARN, "TEST",
                "Concurrent alert", "", "same-key", Duration.ofHours(1)).isPresent();
        };
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(send);
            var second = executor.submit(send);
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(true, false);
        }
        assertThat(notifications.unreadCount(userId)).isEqualTo(1);
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private UUID seed(UUID userId) {
        UUID id = UUID.randomUUID();
        seed(userId, id, OffsetDateTime.now());
        return id;
    }

    private void seed(UUID userId, UUID id, OffsetDateTime createdAt) {
        jdbc.update("""
            insert into notifications (id, user_id, level, category, title, created_at)
            values (?, ?, 'INFO', 'TEST', 'New notification', ?)
            """, id, userId, createdAt);
    }

    private Account member() throws Exception {
        String username = "notify-" + UUID.randomUUID();
        UUID id = insertUser(username, passwordEncoder.encode(PASSWORD), "MEMBER", "ACTIVE");
        var login = mvc.perform(post("/api/v1/auth/login").contentType(APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", username, "password", PASSWORD))))
            .andExpect(status().isOk()).andReturn().getResponse();
        HttpHeaders headers = new HttpHeaders();
        headers.set("Cookie", login.getHeader("Set-Cookie").split(";")[0]);
        headers.set("X-CSRF", login.getHeader("X-CSRF-Token"));
        return new Account(id, headers);
    }

    private UUID insertUser(String username, String passwordHash, String role, String status) {
        return jdbc.queryForObject("""
            insert into users (username, password_hash, role, status)
            values (?, ?, ?, ?) returning id
            """, UUID.class, username, passwordHash, role, status);
    }

    private JsonNode request(MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(mvc.perform(request).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ChannelConfiguration {
        @Bean DeliveryProbe firstChannel() { return new DeliveryProbe(); }
        @Bean DeliveryProbe secondChannel() { return new DeliveryProbe(); }
    }

    static class DeliveryProbe implements NotificationChannel {
        private final ConcurrentLinkedQueue<Notification> delivered = new ConcurrentLinkedQueue<>();

        @Override
        public void dispatch(Notification notification) {
            delivered.add(notification);
        }
    }
}
