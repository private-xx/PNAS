package com.pnas.server.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclRepository;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.GroupRepository;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.AclEntry;
import com.pnas.server.iam.domain.Group;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.pnas.server.iam.domain.AclEntry.PrincipalType.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Transactional
@AutoConfigureMockMvc
class SharedRootsIntegrationTest extends AbstractIntegrationTest {
    private static final String NODES = "/api/v1/nodes";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired GroupRepository groups;
    @Autowired NodeRepository nodes;
    @Autowired AclRepository entries;
    @Autowired AclService acl;
    @Autowired FilesService files;
    private User alice, bob, admin;
    private Group group;
    private Node home, shared, child;
    private String cookie, csrf;

    @BeforeEach
    void setup() throws Exception {
        String hash = users.findByUsername("admin").orElseThrow().getPasswordHash();
        admin = users.save(User.create("share-admin", "管理员", hash, User.Role.ADMIN));
        alice = users.save(User.create("owner", "甲", "unused", User.Role.MEMBER));
        bob = users.save(User.create("reader", "乙", admin.getPasswordHash(), User.Role.MEMBER));
        group = Group.create("family");
        group.getUsers().add(bob);
        groups.save(group);
        home = files.ensureUserHome(alice);
        shared = nodes.save(Node.dir(alice, home, "shared"));
        child = nodes.save(Node.dir(alice, shared, "visible"));
        login(bob);
    }

    private void login(User user) throws Exception {
        var res = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + user.getUsername() + "\",\"password\":\"admin-secret\"}"))
            .andExpect(status().isOk()).andReturn().getResponse();
        cookie = res.getHeader("Set-Cookie").split(";")[0];
        csrf = res.getHeader("X-CSRF-Token");
    }

    private String request(MockHttpServletRequestBuilder req, int expected) throws Exception {
        return mvc.perform(req.header("Cookie", cookie).header("X-CSRF", csrf))
            .andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String roots() throws Exception {
        return request(get(NODES + "/shared-with-me"), 200);
    }

    private String list(Node parent, Node root, int expected) throws Exception {
        var req = get(NODES).param("parentId", parent.getId().toString());
        if (root != null) req.param("shareRootId", root.getId().toString());
        return request(req, expected);
    }

    private void grant(Node n, String perms, boolean inherit) {
        entries.save(AclEntry.of(n, USER, bob.getId(), perms, inherit));
    }

    @Test
    void privateAncestorsStayPrivate() throws Exception {
        Node mine = files.ensureUserHome(bob);
        grant(mine, "r", true);
        grant(shared, "rwd", true);
        entries.save(AclEntry.of(shared, GROUP, group.getId(), "r", true));
        grant(child, "rwd", true);
        nodes.save(Node.dir(alice, home, "private-sibling"));
        grant(nodes.save(Node.file(alice, shared, "hidden-child")), "w", true);
        grant(nodes.save(Node.file(alice, shared, "visible-file")), "r", true);
        String json = roots();
        assertThat(json).doesNotContain(home.getId().toString(), home.getName(), "private-sibling", "hidden-child");
        var dirs = mapper.readValue(json, FilesService.NodeDto[].class);
        assertThat(dirs).extracting(FilesService.NodeDto::id).containsExactlyInAnyOrder(shared.getId(), child.getId());
        for (var root : dirs) assertThat(root.parentId()).isNull();
        assertThat(json).contains("甲", "READ", "CREATE", "UPLOAD", "COPY")
            .doesNotContain("RENAME", "MOVE", "TRASH", "SHARE", "HISTORY", "ROLLBACK");
        String listing = list(shared, shared, 200);
        assertThat(listing).contains("visible-file", "visible").doesNotContain("HISTORY", "ROLLBACK", "TRASH");
        assertThat(json + listing + list(shared, null, 403)).doesNotContain(home.getId().toString(), home.getName(),
            "private-sibling", "hidden-child");
        assertThat(request(get(NODES + "/home"), 200)).isEqualTo("{\"id\":\"" + mine.getId() + "\"}");
        login(admin);
        assertThat(roots()).isEqualTo("[]");
    }

    @Test
    void rootMustBeDirectAndContainTheWholeReadablePath() throws Exception {
        grant(shared, "r", false);
        Node deeper = nodes.save(Node.dir(alice, child, "deeper"));
        grant(deeper, "r", true);
        assertThat(list(shared, shared, 200)).isEqualTo("[]");
        list(deeper, shared, 403);
        list(deeper, deeper, 200);
        list(shared, deeper, 403);
        list(child, child, 403);
        grant(home, "-", true);
        assertThat(roots()).isEqualTo("[]");
        list(deeper, deeper, 403);
    }

    @Test
    void revocationAndGroupExitInvalidateOldUrls() throws Exception {
        grant(shared, "r", true);
        entries.save(AclEntry.of(shared, GROUP, group.getId(), "r", true));
        list(child, child, 403); // 继承 r 不是独立入口
        entries.deleteByPrincipalTypeAndPrincipalId(USER, bob.getId());
        list(child, shared, 200);
        group.getUsers().clear();
        groups.flush();
        assertThat(roots()).isEqualTo("[]");
        list(child, shared, 403);
    }

    @Test
    void truncatedParentLookupIsNotARoot() {
        // 实库外键禁止悬空引用，模拟父查询只找到 shared 而找不到它的非空父 ID。
        NodeRepository truncated = mock(NodeRepository.class);
        when(truncated.findAncestorChain(child.getId())).thenReturn(List.of(child, shared));
        assertThat(new NodeAccess(truncated, entries).activeChain(child.getId())).isEmpty();
    }

    @Test
    void invalidOrTrashedChainClosesBeforeOwnerAndAdmin() throws Exception {
        grant(shared, "r", true);
        home.setTrashedAt(Instant.now());
        assertClosed();
        home.setTrashedAt(null);
        home.setParent(child);
        assertClosed();
        home.setParent(nodes.save(Node.file(alice, null, "not-a-directory")));
        assertClosed();
    }

    private void assertClosed() throws Exception {
        nodes.flush();
        assertThat(roots()).isEqualTo("[]");
        list(child, shared, 403);
        for (User user : new User[]{alice, admin}) {
            var me = new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), UUID.randomUUID());
            assertThat(acl.hasPermission(me, child.getId(), 'r')).isFalse();
            assertThat(acl.canManage(me, child.getId())).isFalse();
            assertThat(acl.hasPermission(me, UUID.randomUUID(), 'r')).isFalse();
        }
    }

    @Test
    void permissionsAndCapabilitiesFollowTheActiveNode() throws Exception {
        grant(shared, "rwd", true);
        var visible = mapper.readValue(list(shared, shared, 200), FilesService.NodeDto[].class);
        assertThat(visible).hasSize(1);
        assertThat(visible[0].capabilities()).containsExactlyInAnyOrder(
            "READ", "CREATE", "UPLOAD", "COPY", "RENAME", "MOVE", "TRASH");
        login(admin);
        child.setTrashedAt(Instant.now());
        nodes.flush();
        request(patch(NODES + "/" + child.getId()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"new-name\"}"), 403);
    }

    @Test
    void nestedDirectEntryCannotBeMutatedByRecipient() throws Exception {
        grant(shared, "rwd", true);
        grant(child, "rwd", true);
        request(patch(NODES + "/" + child.getId()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"new-name\"}"), 403);
        request(delete(NODES + "/" + child.getId()), 403);
    }
}
