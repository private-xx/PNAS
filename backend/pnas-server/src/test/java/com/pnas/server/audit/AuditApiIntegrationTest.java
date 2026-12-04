package com.pnas.server.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.common.RequestContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc
class AuditApiIntegrationTest extends AbstractIntegrationTest {

    private static final String AUDIT = "/api/v1/audit";
    private static final String LOGIN = "/api/v1/auth/login";
    private static final String IP = "192.0.2.8";
    private static final String MEMBER_PASSWORD = "secret123";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    private record Auth(String cookie, String csrf) {}

    @Test
    void onlyAdminsCanReadAuditEvents() throws Exception {
        mvc.perform(get(AUDIT)).andExpect(status().isUnauthorized());
        Auth admin = admin();
        String username = unique("audit-reader");
        createUser(admin, username);
        Auth member = login(username, MEMBER_PASSWORD);

        mvc.perform(get(AUDIT).header("Cookie", member.cookie()))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("forbidden"));
        mvc.perform(get(AUDIT).header("Cookie", member.cookie()).param("actorId", "invalid"))
            .andExpect(status().isForbidden());
        mvc.perform(get(AUDIT + "/nested").header("Cookie", member.cookie()))
            .andExpect(status().isForbidden());
        mvc.perform(get(AUDIT).header("Cookie", admin.cookie()))
            .andExpect(status().isOk());
    }

    @Test
    void loginAuditsIncludeRemoteAddressAndSurviveFailedLoginRollback() throws Exception {
        Auth admin = admin();
        String username = unique("audit-login");
        String userId = createUser(admin, username);
        Auth member = login(username, MEMBER_PASSWORD);
        mvc.perform(post("/api/v1/auth/logout").headers(authHeaders(member)))
            .andExpect(status().isNoContent());

        for (int i = 0; i < 5; i++) {
            mvc.perform(loginRequest(username, "wrong-password"))
                .andExpect(status().isUnauthorized());
        }
        mvc.perform(loginRequest(username, MEMBER_PASSWORD)).andExpect(status().isTooManyRequests());
        String unknown = unique("audit-unknown");
        mvc.perform(loginRequest(unknown, MEMBER_PASSWORD)).andExpect(status().isUnauthorized());
        assertThat(RequestContext.clientIp()).isNull();

        JsonNode successful = query(admin, get(AUDIT).param("action", "AUTH_LOGIN_SUCCESS")
            .param("actorId", userId)).path("items").get(0);
        assertThat(successful.path("actorUsername").asText()).isEqualTo(username);
        assertThat(successful.path("ip").asText()).isEqualTo(IP);
        assertThat(successful.path("detail").size()).isEqualTo(1);
        assertThat(successful.path("detail").path("username").asText()).isEqualTo(username);
        event(admin, "AUTH_LOGOUT", successful.path("resourceId").asText(), username);

        JsonNode failed = query(admin, get(AUDIT).param("action", "AUTH_LOGIN_FAILED")
            .param("actorId", userId)).path("items");
        assertThat(failed).hasSize(6);
        assertThat(failed).allSatisfy(e -> {
            assertThat(e.path("actorUsername").asText()).isEqualTo(username);
            assertThat(e.path("resourceId").asText()).isEqualTo(username);
            assertThat(e.path("ip").asText()).isEqualTo(IP);
            assertThat(e.path("detail").size()).isEqualTo(2);
            assertThat(e.path("detail").path("username").asText()).isEqualTo(username);
        });
        assertThat(failed.get(0).path("detail").path("reason").asText()).isEqualTo("ACCOUNT_LOCKED");
        assertThat(failed.get(1).path("detail").path("reason").asText()).isEqualTo("INVALID_PASSWORD");

        JsonNode missingUser = event(admin, "AUTH_LOGIN_FAILED", unknown, null);
        assertThat(missingUser.path("actorId").isNull()).isTrue();
        assertThat(missingUser.path("ip").asText()).isEqualTo(IP);
        assertThat(missingUser.path("detail").path("reason").asText()).isEqualTo("USER_NOT_FOUND");
    }

    @Test
    void groupMembershipAndManagementChangesAreAudited() throws Exception {
        Auth admin = admin();
        String groupName = unique("audit-group");
        String groupId = id(perform(admin, post("/api/v1/groups"), Map.of("name", groupName)));
        String userId = createUser(admin, unique("audit-group-member"));
        perform(admin, patch("/api/v1/groups/{id}", groupId), Map.of("name", groupName + "-renamed"));
        perform(admin, post("/api/v1/groups/{id}/members", groupId), Map.of("userId", userId));
        perform(admin, delete("/api/v1/groups/{id}/members/{userId}", groupId, userId), null);
        mvc.perform(delete("/api/v1/groups/{id}", groupId).headers(authHeaders(admin)))
            .andExpect(status().isNoContent());

        for (String action : List.of("GROUP_CREATE", "GROUP_RENAME", "GROUP_DELETE")) {
            assertThat(event(admin, action, groupId, "admin").path("resourceType").asText()).isEqualTo("GROUP");
        }
        for (String action : List.of("GROUP_MEMBER_ADD", "GROUP_MEMBER_REMOVE")) {
            assertThat(event(admin, action, groupId, "admin").path("detail").path("userId").asText())
                .isEqualTo(userId);
        }
    }

    @Test
    void backupFinishAndJobOperationsAreAudited() throws Exception {
        Auth admin = admin();
        String deviceId = id(perform(admin, post("/api/v1/devices"),
            Map.of("name", "Audit backup", "platform", "MAC")).path("device"));
        String runId = id(perform(admin, post("/api/v1/backup/runs"),
            Map.of("deviceId", deviceId, "mode", "MANUAL")));
        perform(admin, patch("/api/v1/backup/runs/{id}", runId), Map.of(
            "status", "PARTIAL", "filesSeen", 3, "filesUploaded", 2, "filesFailed", 1, "bytesUploaded", 500));
        JsonNode detail = event(admin, "BACKUP_RUN_FINISH", runId, "admin").path("detail");
        assertThat(detail).isEqualTo(json.valueToTree(Map.of("deviceId", deviceId, "mode", "MANUAL",
            "status", "PARTIAL", "filesUploaded", 2, "filesFailed", 1)));

        String jobId = json.readTree(mvc.perform(post("/api/v1/media/reindex").headers(authHeaders(admin)))
            .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsByteArray())
            .path("jobId").asText();
        perform(admin, post("/api/v1/jobs/{id}/cancel", jobId), null);
        perform(admin, post("/api/v1/jobs/{id}/retry", jobId), null);
        event(admin, "JOB_CANCEL", jobId, "admin");
        event(admin, "JOB_RETRY", jobId, "admin");
    }

    @Test
    void successfulMutationsAreAuditedAndReplaysDoNotDuplicateEvents() throws Exception {
        Auth admin = admin();
        String username = unique("audit-member");
        String userId = createUser(admin, username);
        JsonNode user = event(admin, "USER_CREATE", userId, "admin");
        assertThat(user.path("detail").path("username").asText()).isEqualTo(username);
        assertThat(user.path("detail").path("role").asText()).isEqualTo("MEMBER");

        String oldName = unique("audit-dir");
        String newName = oldName + "-renamed";
        String dirId = perform(admin, post("/api/v1/nodes"), Map.of("name", oldName)).path("id").asText();
        perform(admin, patch("/api/v1/nodes/{id}", dirId), Map.of("name", newName));
        perform(admin, put("/api/v1/nodes/{id}/acl", dirId),
            List.of(Map.of("principalType", "USER", "principalId", userId, "perms", "r")));
        for (int i = 0; i < 2; i++) {
            mvc.perform(delete("/api/v1/nodes/{id}", dirId).headers(authHeaders(admin)))
                .andExpect(status().isNoContent());
        }
        perform(admin, post("/api/v1/nodes/{id}/restore", dirId), null);
        event(admin, "NODE_CREATE_DIR", dirId, "admin");
        JsonNode rename = event(admin, "NODE_RENAME", dirId, "admin").path("detail");
        assertThat(rename.path("oldName").asText()).isEqualTo(oldName);
        assertThat(rename.path("newName").asText()).isEqualTo(newName);
        assertThat(event(admin, "ACL_UPDATE", dirId, "admin").path("detail").path("entryCount").asInt())
            .isEqualTo(1);
        event(admin, "NODE_TRASH", dirId, "admin");
        assertThat(event(admin, "NODE_RESTORE", dirId, "admin").path("detail").path("name").asText())
            .isEqualTo(newName);

        String deviceId = perform(admin, post("/api/v1/devices"),
            Map.of("name", "Audit Mac", "platform", "MAC")).path("device").path("id").asText();
        for (int i = 0; i < 2; i++) {
            mvc.perform(delete("/api/v1/devices/{id}", deviceId).headers(authHeaders(admin)))
                .andExpect(status().isNoContent());
        }
        event(admin, "DEVICE_CREATE", deviceId, "admin");
        event(admin, "DEVICE_REVOKE", deviceId, "admin");

        String uploadId = perform(admin, post("/api/v1/uploads"),
            Map.of("destParentId", dirId, "filename", "audit.txt", "size", 0)).path("uploadId").asText();
        JsonNode complete = perform(admin, post("/api/v1/uploads/{id}/complete", uploadId), null);
        perform(admin, post("/api/v1/uploads/{id}/complete", uploadId), null);
        JsonNode upload = event(admin, "UPLOAD_COMPLETE", complete.path("nodeId").asText(), "admin").path("detail");
        assertThat(upload.path("filename").asText()).isEqualTo("audit.txt");
        assertThat(upload.path("versionNo").asInt()).isEqualTo(1);
        assertThat(upload.path("sizeBytes").asLong(-1)).isZero();
    }

    @Test
    void filtersAndPaginatesAtInclusiveBoundsWithTiedTimestamps() throws Exception {
        Auth admin = admin();
        String action = unique("AUDIT_FILTER");
        UUID actor = UUID.randomUUID();
        String from = "2020-01-02T00:00:00.123456Z";
        String to = "2020-01-03T00:00:00.123456Z";
        UUID lower = seed(action, actor, from);
        UUID tiedFirst = UUID.fromString("ffffffff-0000-0000-0000-000000000000");
        UUID tiedSecond = UUID.fromString("7fffffff-0000-0000-0000-000000000000");
        seed(tiedFirst, action, actor, to);
        seed(tiedSecond, action, actor, to);
        seed(action, actor, "2020-01-02T00:00:00.123455Z");
        seed(action, actor, "2020-01-03T00:00:00.123457Z");
        seed(action, UUID.randomUUID(), to);
        seed(action + "_OTHER", actor, to);

        List<String> ids = new ArrayList<>();
        String cursor = null;
        for (int i = 0; i < 3; i++) {
            var request = get(AUDIT).param("action", action).param("actorId", actor.toString())
                .param("from", from).param("to", to).param("limit", "0");
            if (cursor != null) request.param("cursor", cursor);
            JsonNode page = query(admin, request);
            assertThat(page.path("items")).hasSize(1);
            JsonNode event = page.path("items").get(0);
            ids.add(event.path("id").asText());
            assertThat(event.path("actorUsername").isNull()).isTrue();
            cursor = page.path("nextCursor").asText(null);
            if (i < 2) assertThat(cursor).isNotBlank();
        }
        assertThat(cursor).isNull();
        assertThat(ids).containsExactly(tiedFirst.toString(), tiedSecond.toString(), lower.toString());
    }

    @Test
    void blankActionDoesNotFilterEvents() throws Exception {
        Auth admin = admin();
        UUID actor = UUID.randomUUID();
        UUID event = seed("TEST_BLANK_ACTION", actor, "2020-01-02T00:00:00Z");

        for (String action : List.of("", " \t ")) {
            mvc.perform(get(AUDIT).header("Cookie", admin.cookie())
                    .param("actorId", actor.toString()).param("action", action))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(event.toString()));
        }
    }

    @Test
    void rejectsInvalidCursorAndDates() throws Exception {
        Auth admin = admin();
        for (String parameter : List.of("cursor", "from", "to")) {
            mvc.perform(get(AUDIT).header("Cookie", admin.cookie()).param(parameter, "invalid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("bad_request"));
        }
    }

    private UUID seed(String action, UUID actor, String at) {
        UUID id = UUID.randomUUID();
        seed(id, action, actor, at);
        return id;
    }

    private void seed(UUID id, String action, UUID actor, String at) {
        jdbc.update("""
            insert into audit_events (id, action, actor_id, at, resource_type)
            values (?, ?, ?, ?, 'TEST')
            """, id, action, actor, OffsetDateTime.parse(at));
    }

    private JsonNode event(Auth auth, String action, String resourceId, String username) throws Exception {
        JsonNode items = query(auth, get(AUDIT).param("action", action).param("limit", "200")).path("items");
        var matches = StreamSupport.stream(items.spliterator(), false)
            .filter(e -> resourceId.equals(e.path("resourceId").asText()))
            .toList();
        assertThat(matches).hasSize(1);
        JsonNode found = matches.get(0);
        assertThat(found.path("actorUsername").asText(null)).isEqualTo(username);
        return found;
    }

    private JsonNode query(Auth auth, MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(mvc.perform(request.header("Cookie", auth.cookie()))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private String createUser(Auth auth, String username) throws Exception {
        return id(perform(auth, post("/api/v1/users"), Map.of(
            "username", username, "displayName", username, "password", MEMBER_PASSWORD)));
    }

    private String id(JsonNode node) {
        return node.path("id").asText();
    }

    private JsonNode perform(Auth auth, MockHttpServletRequestBuilder request, Object body) throws Exception {
        request.headers(authHeaders(auth));
        if (body != null) request.contentType(APPLICATION_JSON).content(json.writeValueAsBytes(body));
        return json.readTree(mvc.perform(request).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());
    }

    private HttpHeaders authHeaders(Auth auth) {
        var headers = new HttpHeaders();
        headers.set("Cookie", auth.cookie());
        headers.set("X-CSRF", auth.csrf());
        return headers;
    }

    private Auth admin() throws Exception {
        return login("admin", "admin-secret");
    }

    private Auth login(String username, String password) throws Exception {
        var response = mvc.perform(loginRequest(username, password))
            .andExpect(status().isOk()).andReturn().getResponse();
        return new Auth(response.getHeader("Set-Cookie").split(";")[0], response.getHeader("X-CSRF-Token"));
    }

    private MockHttpServletRequestBuilder loginRequest(String username, String password) throws Exception {
        return post(LOGIN).contentType(APPLICATION_JSON)
            .content(json.writeValueAsBytes(Map.of("username", username, "password", password)))
            .header("X-Forwarded-For", "203.0.113.9")
            .header("Forwarded", "for=203.0.113.9")
            .with(request -> {
                request.setRemoteAddr(IP);
                return request;
            });
    }

    private String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
