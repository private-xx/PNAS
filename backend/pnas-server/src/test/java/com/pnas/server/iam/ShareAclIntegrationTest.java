package com.pnas.server.iam;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclService.EntryDto;
import com.pnas.server.iam.domain.Group;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
class ShareAclIntegrationTest extends AbstractIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired GroupRepository groups;
    @Autowired NodeRepository nodes;
    private final String prefix = UUID.randomUUID().toString();
    private User reader;
    private Node dir;
    private EntryDto rule;
    private String cookie, csrf, url;

    @BeforeEach
    void setup() throws Exception {
        User admin = users.findByUsername("admin").orElseThrow();
        var owner = users.save(User.create("owner-" + prefix, "甲", admin.getPasswordHash(), User.Role.MEMBER));
        reader = users.save(User.create("reader-" + prefix, prefix + "乙", admin.getPasswordHash(), User.Role.MEMBER));
        dir = nodes.save(Node.dir(owner, null, "home"));
        url = "/api/v1/nodes/" + dir.getId();
        rule = new EntryDto("USER", reader.getId(), "w", false);
        login(owner);
    }

    private void login(User user) throws Exception {
        var res = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(java.util.Map.of("username", user.getUsername(), "password", "admin-secret"))))
            .andExpect(status().isOk()).andReturn().getResponse();
        cookie = res.getHeader("Set-Cookie").split(";")[0];
        csrf = res.getHeader("X-CSRF-Token");
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder req, int expected) throws Exception {
        return mvc.perform(req.header("Cookie", cookie).header("X-CSRF", csrf))
            .andExpect(status().is(expected)).andReturn().getResponse();
    }

    private MockHttpServletResponse replace(String etag, List<EntryDto> rules, int expected) throws Exception {
        var req = put(url + "/acl").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(rules));
        if (etag != null) req.header("If-Match", etag);
        return send(req, expected);
    }

    @Test
    void staleAclDoesNotOverwrite() throws Exception {
        replace("\"stale\"", List.of(rule), 412);
        String first = send(get(url + "/acl"), 200).getHeader("ETag");
        assertThat(first).matches("\"[^\"]+\"");
        var group = groups.save(Group.create(prefix));
        var other = new EntryDto("GROUP", group.getId(), "rd", true);
        var saved = replace(first, List.of(rule, other), 200);
        String next = saved.getHeader("ETag");
        assertThat(next).isNotNull().isNotEqualTo(first);
        replace(first, List.of(), 412);
        var after = send(get(url + "/acl"), 200);
        assertThat(after.getHeader("ETag")).isEqualTo(next);
        assertThat(json.readValue(after.getContentAsByteArray(), EntryDto[].class)).containsExactly(other, rule);
        assertThat(replace(null, List.of(other, rule), 200).getHeader("ETag")).isEqualTo(next);
        replace(next, List.of(), 200);
    }

    @Test
    void conditionalUpdatesStillCheckLegacySubtrees() throws Exception {
        var legacyOwner = users.save(User.create("legacy-" + prefix, "丙", "unused", User.Role.MEMBER));
        nodes.save(Node.dir(legacyOwner, dir, "legacy"));
        String tag = send(get(url + "/acl"), 200).getHeader("ETag");
        replace(tag, List.of(new EntryDto("USER", reader.getId(), "w", true)), 409);
        assertThat(send(get(url + "/acl"), 200).getHeader("ETag")).isEqualTo(tag);
        replace(tag, List.of(rule), 200);
    }

    @Test
    void disabledUsersCanBeKeptOrRemovedButNotAdded() throws Exception {
        replace(null, List.of(rule), 200);
        reader.setStatus(User.Status.DISABLED);
        users.save(reader);
        assertThat(send(get(url + "/share-targets").param("q", prefix), 200).getContentAsString()).isEqualTo("[]");
        replace(null, List.of(rule), 200);
        replace(null, List.of(new EntryDto("USER", reader.getId(), "rw", true)), 400);
        replace(null, List.of(), 200);
        replace(null, List.of(rule), 400);
    }

    @Test
    void targetsHaveOnlyPublicFieldsAndStableLimit() throws Exception {
        var group = groups.save(Group.create(prefix + "丙"));
        var query = url + "/share-targets?q=" + prefix.toUpperCase();
        var targets = json.readTree(send(get(query), 200).getContentAsByteArray());
        assertThat(targets.size()).isEqualTo(2);
        assertThat(targets).allSatisfy(t -> assertThat(t.size()).isEqualTo(3));
        assertThat(targets).anySatisfy(t -> {
            assertThat(t.path("principalType").asText()).isEqualTo("GROUP");
            assertThat(t.path("principalId").asText()).isEqualTo(group.getId().toString());
            assertThat(t.path("displayName").asText()).isEqualTo(group.getName());
        });
        assertThat(targets).anySatisfy(t -> assertThat(t.path("principalId").asText()).isEqualTo(reader.getId().toString()));
        for (int i = 21; i >= 0; i--) groups.save(Group.create(prefix + "%" + String.format("%02d", i)));
        var result = send(get(url + "/share-targets").param("q", prefix + "%"), 200);
        var limited = json.readTree(result.getContentAsByteArray());
        assertThat(limited.size()).isEqualTo(20);
        for (int i = 0; i < 20; i++) {
            assertThat(limited.get(i).path("displayName").asText()).isEqualTo(prefix + "%" + String.format("%02d", i));
        }
    }

    @Test
    void deviceAndNonManagerCannotAccessSharingSettings() throws Exception {
        replace(null, List.of(new EntryDto("USER", reader.getId(), "rwd", true)), 200);
        var device = send(post("/api/v1/devices").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"Laptop\",\"platform\":\"MAC\"}"), 200);
        String bearer = "Bearer " + json.readTree(device.getContentAsByteArray()).path("token").asText();
        login(reader);
        for (String path : List.of("/share-targets", "/acl")) {
            mvc.perform(get(url + path).header("Authorization", bearer)).andExpect(status().isForbidden());
            send(get(url + path), 403);
        }
        mvc.perform(put(url + "/acl").header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
            .content("[]")).andExpect(status().isForbidden());
        replace(null, List.of(), 403);
    }

    @Test
    void oldFileAclStillWorksButFileIsNotAShareTargetDirectory() throws Exception {
        var file = nodes.save(Node.file(dir.getOwner(), dir, "file"));
        url = "/api/v1/nodes/" + file.getId();
        replace(null, List.of(rule), 200);
        assertThat(json.readValue(send(get(url + "/acl"), 200).getContentAsByteArray(), EntryDto[].class))
            .containsExactly(rule);
        send(get(url + "/share-targets"), 400);
    }
}
