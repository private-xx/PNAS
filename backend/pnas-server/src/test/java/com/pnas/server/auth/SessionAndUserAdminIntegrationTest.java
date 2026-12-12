package com.pnas.server.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.common.error.ErrorCode;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.iam.domain.User;
import com.pnas.server.stream.StreamTicketService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc
class SessionAndUserAdminIntegrationTest extends AbstractIntegrationTest {
    private static final String SESSION = "/api/v1/auth/session";
    private static final String SESSIONS = "/api/v1/auth/sessions";
    private static final String USERS = "/api/v1/users";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired UserService userService;
    @Autowired PasswordEncoder encoder;
    @Autowired AuthService auth;
    @Autowired TransactionTemplate transaction;
    @Autowired FilesService files;
    @Autowired NodeRepository nodes;
    @Autowired StreamTicketService tickets;

    @Test
    void accountFailuresCommitEvenWhenCallingTransactionRollsBack() {
        String username = "rollback-" + UUID.randomUUID();
        assertThatThrownBy(() -> transaction.executeWithoutResult(
            status -> auth.createSession(username, "bad", null)))
            .isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.code()).isEqualTo(ErrorCode.INVALID_CREDENTIALS));
        assertThat(jdbc.queryForObject("""
            select failures from login_attempts where scope = 'USER' and key = ?
            """, Integer.class, username)).isEqualTo(1);
    }

    @Test
    void failuresFromOneIpAcrossAccountsSurviveLoginRollbacksAndSuccess() throws Exception {
        String ip = "198.51.100.21";
        User member = newMember();
        for (int i = 0; i < 19; i++) {
            mvc.perform(loginRequest("unknown-" + UUID.randomUUID(), "bad", ip))
                .andExpect(status().isUnauthorized());
        }
        login(member.getUsername(), "secret123", ip, "test");
        mvc.perform(loginRequest("unknown-" + UUID.randomUUID(), "bad", ip))
            .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("""
            select failures = 20 and lock_level = 1
                and locked_until between now() + interval '9 minutes' and now() + interval '10 minutes'
            from login_attempts where scope = 'IP' and key = ?
            """, Boolean.class, ip)).isTrue();

        mvc.perform(loginRequest(member.getUsername(), "secret123", ip))
            .andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("account_locked"));
        assertThat(jdbc.queryForList("""
            select detail->>'reason' from audit_events
            where actor_id = ? and action = 'AUTH_LOGIN_FAILED'
            """, String.class, member.getId())).containsExactly("IP_LOCKED");

        jdbc.update("update login_attempts set locked_until = now() - interval '1 second' where key = ?", ip);
        mvc.perform(loginRequest("unknown-" + UUID.randomUUID(), "bad", ip))
            .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("""
            select failures = 1 and lock_level = 1 and locked_until is null
            from login_attempts where scope = 'IP' and key = ?
            """, Boolean.class, ip)).isTrue();
    }

    @Test
    void concurrentAccountFailuresAccumulateAndTimeoutIncreasesAfterExpiry() throws Exception {
        User member = newMember();
        String ip = "198.51.100.22";
        try (var executor = Executors.newFixedThreadPool(5)) {
            var failures = IntStream.range(0, 5).mapToObj(i -> (Callable<Void>) () -> {
                mvc.perform(loginRequest(member.getUsername(), "bad", ip)).andExpect(status().isUnauthorized());
                return null;
            }).toList();
            for (var result : executor.invokeAll(failures)) {
                result.get();
            }
        }
        String username = member.getUsername();
        assertThat(jdbc.queryForObject("""
            select failures = 5 and lock_level = 1
                and locked_until between now() + interval '4 minutes' and now() + interval '5 minutes'
            from login_attempts where scope = 'USER' and key = ?
            """, Boolean.class, username)).isTrue();

        jdbc.update("update login_attempts set locked_until = now() - interval '1 second' where key = ?", username);
        for (int i = 0; i < 5; i++) {
            mvc.perform(loginRequest(username, "bad", ip)).andExpect(status().isUnauthorized());
        }
        assertThat(jdbc.queryForObject("""
            select failures = 5 and lock_level = 2
                and locked_until between now() + interval '14 minutes' and now() + interval '15 minutes'
            from login_attempts where scope = 'USER' and key = ?
            """, Boolean.class, username)).isTrue();

        jdbc.update("update login_attempts set locked_until = now() - interval '1 second' where key = ?", username);
        login(username, "secret123", ip, "test");
        assertThat(jdbc.queryForList("select key from login_attempts where scope = 'USER' and key = ?",
            String.class, username)).isEmpty();
    }

    @Test
    void listsOnlyOwnActiveSessionsAndRevokesWithCsrf() throws Exception {
        User member = newMember();
        User other = newMember();
        String ip = "198.51.100.23";
        Credentials first = login(member.getUsername(), "secret123", ip, "first");
        Credentials current = login(member.getUsername(), "secret123", ip, "a" + "b".repeat(260));
        Credentials foreign = login(other.getUsername(), "secret123", ip, "foreign");
        MvcResult listed = mvc.perform(current.with(get(SESSIONS)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[0].current").value(true))
            .andExpect(jsonPath("$[0].clientIp").value(ip))
            .andExpect(jsonPath("$[0].userAgent").value("a" + "b".repeat(255)))
            .andExpect(jsonPath("$[0].createdAt").isString())
            .andExpect(jsonPath("$[0].lastSeenAt").isString())
            .andExpect(jsonPath("$[0].expiresAt").isString())
            .andExpect(jsonPath("$[0].tokenHash").doesNotHaveJsonPath())
            .andExpect(jsonPath("$[0].csrfHash").doesNotHaveJsonPath())
            .andExpect(jsonPath("$[1].current").value(false))
            .andReturn();
        String previousId = json(listed).get(1).get("id").asText();
        String foreignId = json(mvc.perform(foreign.with(get(SESSIONS))).andReturn()).get(0).get("id").asText();
        mvc.perform(delete(SESSIONS + "/" + previousId).header(HttpHeaders.COOKIE, current.cookie()))
            .andExpect(status().isForbidden());
        mvc.perform(current.with(delete(SESSIONS + "/" + foreignId))).andExpect(status().isNotFound());
        mvc.perform(current.with(delete(SESSIONS + "/" + UUID.randomUUID()))).andExpect(status().isNotFound());
        mvc.perform(current.with(delete(SESSIONS + "/" + previousId))).andExpect(status().isNoContent());
        mvc.perform(current.with(delete(SESSIONS + "/" + previousId))).andExpect(status().isNoContent());
        mvc.perform(first.with(get(SESSION))).andExpect(status().isUnauthorized());

        Credentials another = login(member.getUsername(), "secret123", ip, "another");
        mvc.perform(current.with(post(SESSIONS + "/revoke-others")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.revoked").value(1));
        mvc.perform(another.with(get(SESSION))).andExpect(status().isUnauthorized());
        mvc.perform(current.with(get(SESSIONS))).andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].current").value(true));
        assertThat(jdbc.queryForList("""
            select action from audit_events where actor_id = ?
            and action in ('SESSION_REVOKE', 'SESSION_REVOKE_OTHERS')
            """, String.class, member.getId())).containsExactlyInAnyOrder("SESSION_REVOKE", "SESSION_REVOKE_OTHERS");
    }

    @Test
    void cookieAuthenticationTouchesOnlyAfterThrottleWindow() throws Exception {
        User member = newMember();
        Credentials session = login(member.getUsername(), "secret123", "198.51.100.24", "test");
        Object seen = jdbc.queryForObject("select last_seen_at from http_sessions where user_id = ?",
            Object.class, member.getId());
        assertThat(seen).isNotNull();
        mvc.perform(session.with(get(SESSION))).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select last_seen_at from http_sessions where user_id = ?",
            Object.class, member.getId())).isEqualTo(seen);

        jdbc.update("update http_sessions set last_seen_at = null where user_id = ?", member.getId());
        mvc.perform(session.with(get(SESSION))).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("""
            select last_seen_at >= now() - interval '60 seconds'
            from http_sessions where user_id = ?
            """, Boolean.class, member.getId())).isTrue();
    }

    @Test
    void adminDisablesSessionsAndDevicesAndReenablingDoesNotRestoreEither() throws Exception {
        User member = newMember();
        String ip = "198.51.100.25";
        Credentials admin = login("admin", "admin-secret", ip, "admin");
        Credentials session = login(member.getUsername(), "secret123", ip, "member");
        String pat = createDevice(session);
        issueTicket(member);
        mvc.perform(get(SESSIONS).header(HttpHeaders.AUTHORIZATION, "Bearer " + pat))
            .andExpect(status().isUnauthorized());
        mvc.perform(session.with(get(USERS))).andExpect(status().isForbidden());
        mvc.perform(session.with(changeStatus(member.getId(), "DISABLED"))).andExpect(status().isForbidden());
        var before = json(mvc.perform(admin.with(get(USERS))).andExpect(status().isOk()).andReturn());
        JsonNode memberRow = StreamSupport.stream(before.spliterator(), false)
            .filter(row -> row.get("id").asText().equals(member.getId().toString())).findFirst().orElseThrow();
        assertThat(memberRow.get("activeSessionCount").asInt()).isEqualTo(1);
        assertThat(memberRow.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(memberRow.has("passwordHash")).isFalse();

        mvc.perform(admin.with(changeStatus(member.getId(), "DISABLED"))).andExpect(status().isNoContent());
        assertThat(activeCredentials(member.getId())).containsExactly(0, 0, 0);
        mvc.perform(session.with(get(SESSION))).andExpect(status().isUnauthorized());
        mvc.perform(get(SESSION).header(HttpHeaders.AUTHORIZATION, "Bearer " + pat)).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForList("""
            select (detail->>'username') || ':' || (detail->>'oldStatus') || ':' || (detail->>'newStatus')
            from audit_events where resource_id = ? and action = 'USER_STATUS_UPDATE'
            """, String.class, member.getId().toString()))
            .containsExactly(member.getUsername() + ":ACTIVE:DISABLED");

        mvc.perform(admin.with(changeStatus(member.getId(), "ACTIVE"))).andExpect(status().isNoContent());
        mvc.perform(session.with(get(SESSION))).andExpect(status().isUnauthorized());
        mvc.perform(get(SESSION).header(HttpHeaders.AUTHORIZATION, "Bearer " + pat)).andExpect(status().isUnauthorized());
        Credentials fresh = login(member.getUsername(), "secret123", ip, "new session");
        mvc.perform(fresh.with(get(SESSION))).andExpect(status().isOk());

        UUID adminId = users.findByUsername("admin").orElseThrow().getId();
        mvc.perform(admin.with(changeStatus(adminId, "DISABLED"))).andExpect(status().isBadRequest());
        mvc.perform(admin.with(get(USERS))).andExpect(status().isOk());
    }

    @Test
    void roleChangeRevokesOnlyOnChange() throws Exception {
        User member = newMember();
        UUID id = member.getId();
        String ip = "198.51.100.27";
        Credentials admin = login("admin", "admin-secret", ip, "admin");
        for (String role : List.of("ADMIN", "MEMBER")) {
            User current = users.findById(id).orElseThrow();
            Credentials session = login(current.getUsername(), "secret123", ip, "member");
            String pat = createDevice(session);
            issueTicket(current);
            String name = "成员-" + role;
            mvc.perform(admin.with(edit(id, "{\"displayName\":\"  " + name + "  \"}")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.username").value(member.getUsername()))
                .andExpect(jsonPath("$.displayName").value(name))
                .andExpect(jsonPath("$.role").value(current.getRole().name()))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.createdAt").isString())
                .andExpect(jsonPath("$.activeSessionCount").value(1))
                .andExpect(jsonPath("$.passwordHash").doesNotHaveJsonPath());
            mvc.perform(admin.with(edit(id, """
                {"displayName":"%s","role":"%s"}
                """.formatted(name, current.getRole())))).andExpect(status().isOk());
            assertThat(activeCredentials(id)).containsExactly(1, 1, 1);
            mvc.perform(session.with(get(SESSION))).andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value(name));

            mvc.perform(admin.with(edit(id, "{\"role\":\"" + role + "\"}")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value(role))
                .andExpect(jsonPath("$.displayName").value(name))
                .andExpect(jsonPath("$.activeSessionCount").value(0));
            var activeCredentials = activeCredentials(id);
            assertThat(activeCredentials).containsExactly(0, 0, 0);
            mvc.perform(session.with(get(SESSION))).andExpect(status().isUnauthorized());
            mvc.perform(get(SESSION).header(HttpHeaders.AUTHORIZATION, "Bearer " + pat))
                .andExpect(status().isUnauthorized());
        }
        assertThat(jdbc.queryForList("""
            select (detail->>'oldRole') || ':' || (detail->>'newRole') from audit_events
            where resource_type = 'USER' and resource_id = ? and actor_id = ? and action = 'USER_UPDATE'
            """, String.class, id.toString(), users.findByUsername("admin").orElseThrow().getId()))
            .containsExactlyInAnyOrder("MEMBER:MEMBER", "MEMBER:ADMIN", "ADMIN:ADMIN", "ADMIN:MEMBER");
    }

    @Test
    void editRejectsInvalidFieldsAndSelfDemotion() throws Exception {
        Credentials admin = login("admin", "admin-secret", "198.51.100.28", "admin");
        UUID adminId = users.findByUsername("admin").orElseThrow().getId();
        User member = newMember();
        for (String body : List.of("{}", "{\"displayName\":\"  \"}", "{\"role\":\"OWNER\"}", "{\"role\":0}",
                "{\"displayName\":false}", "{\"role\":null}", "{\"username\":\"new\",\"displayName\":\"New\"}",
                "{\"displayName\":\"New\",\"status\":\"DISABLED\"}")) {
            mvc.perform(admin.with(edit(member.getId(), body))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("bad_request"));
        }
        assertThat(users.findById(member.getId()).orElseThrow().getDisplayName()).isEqualTo("Member");
        mvc.perform(admin.with(edit(UUID.randomUUID(), "{\"role\":\"ADMIN\"}"))).andExpect(status().isNotFound());
        mvc.perform(admin.with(edit(adminId, "{\"role\":\"MEMBER\"}"))).andExpect(status().isBadRequest());
        mvc.perform(admin.with(changeStatus(adminId, "DISABLED"))).andExpect(status().isBadRequest());
        mvc.perform(admin.with(edit(adminId, "{\"role\":\"ADMIN\"}"))).andExpect(status().isOk());
        mvc.perform(admin.with(get(USERS))).andExpect(status().isOk());
    }

    @Test
    void userAdministrationRequiresInteractiveAdminAndCsrf() throws Exception {
        User member = newMember();
        String ip = "198.51.100.29";
        Credentials admin = login("admin", "admin-secret", ip, "admin");
        Credentials session = login(member.getUsername(), "secret123", ip, "member");
        String body = "{\"role\":\"ADMIN\"}";
        mvc.perform(edit(member.getId(), body).header(HttpHeaders.COOKIE, admin.cookie()))
            .andExpect(status().isForbidden());
        mvc.perform(session.with(edit(member.getId(), body))).andExpect(status().isForbidden());
        String bearer = "Bearer " + createDevice(admin);
        mvc.perform(get(SESSION).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isOk());
        for (var request : List.of(get(USERS), edit(member.getId(), body), changeStatus(member.getId(), "DISABLED"),
                post(USERS + "/{id}/revoke-sessions", member.getId()),
                post(USERS).contentType(MediaType.APPLICATION_JSON).content("{}"))) {
            mvc.perform(request.header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isForbidden());
        }
    }

    @Test
    void concurrentDemoteAndDisable() throws Exception {
        // 保留引导管理员，避免仅靠人数下限就让已失权的操作者碰巧被拒绝。
        UUID a = users.save(User.create("a-" + UUID.randomUUID(), "A", "unused", User.Role.ADMIN)).getId();
        UUID b = users.save(User.create("b-" + UUID.randomUUID(), "B", "unused", User.Role.ADMIN)).getId();
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            // 模拟两个请求均已通过认证，分别进入独立的服务事务。
            var demote = executor.submit(() -> tryChange(start, () -> userService.update(a, b, null, User.Role.MEMBER)));
            var disable = executor.submit(() -> tryChange(start, () -> userService.updateStatus(b, a, User.Status.DISABLED)));
            var commits = List.of(demote.get(10, TimeUnit.SECONDS), disable.get(10, TimeUnit.SECONDS));
            var activeAdmins = jdbc.queryForObject("""
                select count(*) from users where id in (?, ?) and role = 'ADMIN' and status = 'ACTIVE'
                """, Integer.class, a, b);
            assertThat(activeAdmins).isEqualTo(1);
            assertThat(commits).containsExactlyInAnyOrder(true, false);
        } finally {
            jdbc.update("update users set role = 'MEMBER' where id in (?, ?)", a, b);
        }
    }

    private static boolean tryChange(CyclicBarrier start, Runnable change) throws Exception {
        start.await(5, TimeUnit.SECONDS);
        try {
            change.run();
            return true;
        } catch (BusinessException e) {
            assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN);
            return false;
        }
    }

    @Test
    void adminRevokesOnlyActiveSessionsOfSelectedUser() throws Exception {
        User member = newMember();
        String ip = "198.51.100.26";
        Credentials admin = login("admin", "admin-secret", ip, "admin");
        login(member.getUsername(), "secret123", ip, "expired");
        jdbc.update("update http_sessions set expires_at = now() - interval '1 second' where user_id = ?", member.getId());
        Credentials active = login(member.getUsername(), "secret123", ip, "active");
        String path = USERS + "/" + member.getId() + "/revoke-sessions";

        mvc.perform(admin.with(post(path))).andExpect(status().isOk()).andExpect(jsonPath("$.revoked").value(1));
        mvc.perform(admin.with(post(path))).andExpect(status().isOk()).andExpect(jsonPath("$.revoked").value(0));
        mvc.perform(active.with(get(SESSION))).andExpect(status().isUnauthorized());
        mvc.perform(admin.with(get(SESSION))).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("""
            select count(*) from audit_events where action = 'ADMIN_SESSION_REVOKE' and resource_id = ?
            """, Long.class, member.getId().toString())).isEqualTo(2);
    }

    private User newMember() {
        String username = "m5b-" + UUID.randomUUID();
        return users.save(User.create(username, "Member", encoder.encode("secret123"), User.Role.MEMBER));
    }

    private String createDevice(Credentials session) throws Exception {
        MvcResult device = mvc.perform(session.with(post("/api/v1/devices"))
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"name":"Laptop","platform":"MAC"}
                """)).andExpect(status().isOk()).andReturn();
        return json(device).get("token").asText();
    }

    private void issueTicket(User user) {
        var file = nodes.save(Node.file(user, files.ensureUserHome(user), UUID.randomUUID() + ".mp4"));
        var me = new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), UUID.randomUUID());
        tickets.issue(me, file.getId());
    }

    private List<Integer> activeCredentials(UUID id) {
        return jdbc.queryForObject("""
            select (select count(*) from http_sessions where user_id = ? and revoked_at is null and expires_at > now()),
                   (select count(*) from devices where user_id = ? and revoked_at is null),
                   (select count(*) from stream_tickets where user_id = ?)
            """, (rs, row) -> List.of(rs.getInt(1), rs.getInt(2), rs.getInt(3)), id, id, id);
    }

    private Credentials login(String username, String password, String ip, String userAgent) throws Exception {
        var response = mvc.perform(loginRequest(username, password, ip).header(HttpHeaders.USER_AGENT, userAgent))
            .andExpect(status().isOk()).andReturn().getResponse();
        return new Credentials(response.getHeader(HttpHeaders.SET_COOKIE).split(";")[0],
            response.getHeader("X-CSRF-Token"));
    }

    private static MockHttpServletRequestBuilder loginRequest(String username, String password, String ip) {
        return post("/api/v1/auth/login").with(req -> {
            req.setRemoteAddr(ip);
            return req;
        }).contentType(MediaType.APPLICATION_JSON).content("""
            {"username":"%s","password":"%s"}
            """.formatted(username, password));
    }

    private static MockHttpServletRequestBuilder edit(UUID userId, String body) {
        return patch(USERS + "/{id}", userId).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder changeStatus(UUID userId, String status) {
        return patch(USERS + "/" + userId + "/status").contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"status":"%s"}
                """.formatted(status));
    }

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsByteArray());
    }

    private record Credentials(String cookie, String csrf) {
        MockHttpServletRequestBuilder with(MockHttpServletRequestBuilder request) {
            return request.header(HttpHeaders.COOKIE, cookie).header("X-CSRF", csrf);
        }
    }
}
