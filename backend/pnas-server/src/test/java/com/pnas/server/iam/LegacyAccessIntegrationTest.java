package com.pnas.server.iam;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclService.EntryDto;
import com.pnas.server.iam.domain.AclEntry;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 直接写入旧数据；请求结束后在独立事务中检查是否真的回滚。 */
@AutoConfigureMockMvc
class LegacyAccessIntegrationTest extends AbstractIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired GroupRepository groups;
    @Autowired GroupService groupService;
    @Autowired NodeRepository nodes;
    @Autowired AclRepository entries;
    @Autowired AclService acl;
    @Autowired LegacyAccessGuard guard;

    private String cookie, csrf;
    private User alice, bob;
    private SessionPrincipal reader;
    private Node root, boundary, leaf;
    private UUID group;

    @BeforeEach
    void legacyTree() throws Exception {
        var login = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"admin-secret\"}"))
            .andExpect(status().isOk()).andReturn().getResponse();
        cookie = login.getHeader("Set-Cookie").split(";")[0];
        csrf = login.getHeader("X-CSRF-Token");
        alice = member();
        bob = member();
        reader = principal(member());
        root = nodes.save(Node.dir(alice, null, "root"));
        boundary = nodes.save(Node.dir(bob, root, "legacy"));
        leaf = nodes.save(Node.dir(bob, boundary, "leaf"));
        group = groupService.create("legacy-" + UUID.randomUUID()).id();
    }

    @Test
    void removingDenyCannotExpandLegacyTree() throws Exception {
        groupService.addMember(group, reader.userId());
        var personal = new EntryDto("USER", reader.userId(), "r", true);
        var deny = new EntryDto("GROUP", group, "-", true);
        seed(root, personal, deny);
        assertDenied(personal, deny);

        int status = request(delete("/api/v1/groups/{id}/members/{user}", group, reader.userId()), null);
        assertThat(status).as("退组后实际读取权限: %s", can(leaf, 'r')).isEqualTo(409);
        assertDenied(personal, deny);
        assertThat(request(delete("/api/v1/groups/{id}", group), null)).isEqualTo(409);
        assertDenied(personal, deny);
        assertThat(replace(root, personal)).isEqualTo(409);
        assertDenied(personal, deny);

        assertThat(replace(root, deny)).isEqualTo(200);
        assertThat(request(delete("/api/v1/groups/{id}", group), null)).isEqualTo(204);
        assertThat(can(leaf, 'r')).isFalse();
    }

    private void assertDenied(EntryDto personal, EntryDto deny) {
        assertThat(groups.findGroupIdsByUserId(reader.userId())).containsExactly(group);
        assertThat(acl.listAcl(principal(alice), root.getId())).containsExactlyInAnyOrder(personal, deny);
        assertThat(can(boundary, 'r')).isFalse();
        assertThat(can(leaf, 'r')).isFalse();
    }

    @Test
    @Transactional // 回滚故意构造的环，避免影响同库其他测试
    void boundaryLookupAndProtectedScopeHandleOverlappingStartsAndCycles() {
        var sibling = nodes.save(Node.dir(alice, root, "ordinary"));
        assertThat(guard.containsBoundary(root.getId())).isTrue();
        assertThat(guard.containsBoundary(boundary.getId())).isTrue();
        assertThat(guard.containsBoundary(sibling.getId())).isFalse();
        assertThat(nodes.findProtectedNodeIds(Set.of(root.getId(), leaf.getId())))
            .containsExactlyInAnyOrder(boundary.getId(), leaf.getId());
        assertThat(nodes.findProtectedNodeIds(Set.of(leaf.getId()))).containsExactly(leaf.getId());

        root.setParent(leaf);
        nodes.save(root);
        assertThat(guard.containsBoundary(leaf.getId())).isTrue();
        assertThat(nodes.findProtectedNodeIds(Set.of(leaf.getId())))
            .containsExactlyInAnyOrder(root.getId(), boundary.getId(), leaf.getId(), sibling.getId());
    }

    @Test
    void newPersonalGrantInsideBoundaryReturnsActionableConflict() throws Exception {
        var grant = new EntryDto("USER", reader.userId(), "w", false);
        var response = mvc.perform(put("/api/v1/nodes/{id}/acl", leaf.getId())
                .header("Cookie", cookie).header("X-CSRF", csrf).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(List.of(grant))))
            .andExpect(status().isConflict()).andReturn().getResponse();
        var error = json.readTree(response.getContentAsByteArray());
        assertThat(error.path("code").asText()).isEqualTo("conflict");
        assertThat(error.path("message").asText()).contains("先撤销", "正向授权").doesNotContain(leaf.getName());
        assertThat(entries.findByNodeId(leaf.getId())).isEmpty();
    }

    @Test
    void joiningGroupCannotAddWriteEvenWhenReadAlreadyGranted() throws Exception {
        seed(root, new EntryDto("USER", reader.userId(), "r", true), new EntryDto("GROUP", group, "w", true));
        assertThat(request(post("/api/v1/groups/{id}/members", group), Map.of("userId", reader.userId())))
            .isEqualTo(409);
        assertThat(groups.findGroupIdsByUserId(reader.userId())).isEmpty();
        assertThat(can(leaf, 'r')).isTrue();
        assertThat(can(leaf, 'w')).isFalse();
    }

    @Test
    void removingNearestRuleInsideLegacyTreeCannotRevealInheritedDelete() throws Exception {
        groupService.addMember(group, reader.userId());
        seed(root, new EntryDto("USER", reader.userId(), "rd", true));
        var nearest = new EntryDto("GROUP", group, "r", true);
        seed(leaf, nearest);
        assertThat(can(boundary, 'd')).isTrue();
        assertThat(can(leaf, 'd')).isFalse();
        assertThat(replace(leaf)).isEqualTo(409);
        assertThat(request(delete("/api/v1/groups/{id}/members/{user}", group, reader.userId()), null)).isEqualTo(409);
        assertThat(acl.listAcl(principal(bob), leaf.getId())).containsExactly(nearest);
        assertThat(can(leaf, 'd')).isFalse();
    }

    @Test
    void leavingReadOnlyGroupKeepsInheritedBackupAccessReadOnly() throws Exception {
        boundary.setParent(nodes.save(Node.dir(alice, root, "自动备份")));
        nodes.save(boundary);
        groupService.addMember(group, reader.userId());
        seed(root, new EntryDto("USER", reader.userId(), "rw", true));
        seed(boundary, new EntryDto("GROUP", group, "r", true));
        assertThat(can(leaf, 'r')).isTrue();
        assertThat(can(leaf, 'w')).isFalse();

        assertThat(request(delete("/api/v1/groups/{id}/members/{user}", group, reader.userId()), null)).isEqualTo(200);
        assertThat(groups.findGroupIdsByUserId(reader.userId())).isEmpty();
        assertThat(can(leaf, 'r')).isTrue();
        assertThat(can(leaf, 'w')).isFalse();
        assertThat(acl.hasPermission(principal(bob), leaf.getId(), 'w')).isTrue();
    }

    @Test
    void leavingGroupCannotRevealReadOnTrashedBackupSubtree() throws Exception {
        boundary.setParent(nodes.save(Node.dir(alice, root, "自动备份")));
        boundary.setTrashedAt(Instant.now());
        nodes.save(boundary);
        groupService.addMember(group, reader.userId());
        seed(root, new EntryDto("USER", reader.userId(), "r", true));
        // 旧写权限被裁剪为空，但仍是最近命中层，不能穿透或补授 r。
        seed(leaf, new EntryDto("GROUP", group, "wd", true));
        assertThat(request(delete("/api/v1/groups/{id}/members/{user}", group, reader.userId()), null)).isEqualTo(409);
        assertThat(groups.findGroupIdsByUserId(reader.userId())).containsExactly(group);
    }

    @Test
    void ancestorChangeChecksTrashedDescendantsEvenIfBoundaryAccessIsUnchanged() throws Exception {
        groupService.addMember(group, reader.userId());
        seed(boundary, new EntryDto("USER", reader.userId(), "r", false));
        boundary.setTrashedAt(Instant.now());
        nodes.save(boundary);
        assertThat(guard.containsBoundary(root.getId())).isTrue();
        var grant = new EntryDto("GROUP", group, "rw", true);
        assertThat(replace(root, grant)).isEqualTo(409);
        assertThat(entries.findByNodeId(root.getId())).isEmpty();
        assertThat(can(leaf, 'w')).isFalse();
        assertThat(replace(root, new EntryDto("GROUP", group, "rw", false))).isEqualTo(200);
        assertThat(can(root, 'w')).isTrue();
        assertThat(can(leaf, 'w')).isFalse();
    }

    @Test
    void narrowingUnrelatedGroupsAndEmergencyDisableRemainPossible() throws Exception {
        seed(root, new EntryDto("USER", reader.userId(), "rwd", true));
        assertThat(replace(root, new EntryDto("USER", reader.userId(), "r", true))).isEqualTo(200);
        assertThat(can(leaf, 'r')).isTrue();
        assertThat(can(leaf, 'w')).isFalse();
        groupService.addMember(group, reader.userId());
        groupService.removeMember(group, reader.userId());
        groupService.delete(group);
        assertThat(request(patch("/api/v1/users/{id}/status", reader.userId()), Map.of("status", "DISABLED")))
            .isEqualTo(204);
        assertThat(users.findById(reader.userId()).orElseThrow().getStatus()).isEqualTo(User.Status.DISABLED);
    }

    @Test
    void ordinarySiblingCanBeSharedAndExistingOwnerAndAdminKeepFullAccess() throws Exception {
        var sibling = nodes.save(Node.dir(alice, root, "ordinary"));
        assertThat(replace(sibling, new EntryDto("USER", reader.userId(), "rw", true))).isEqualTo(200);
        assertThat(can(sibling, 'w')).isTrue();
        var admin = users.findByUsername("admin").orElseThrow();
        assertThat(replace(root, new EntryDto("USER", bob.getId(), "-", true),
            new EntryDto("USER", admin.getId(), "-", true))).isEqualTo(200);
        assertThat(acl.hasPermission(principal(bob), leaf.getId(), 'd')).isTrue();
        assertThat(acl.hasPermission(principal(admin), leaf.getId(), 'd')).isTrue();
        assertThat(replace(root, new EntryDto("USER", bob.getId(), "rw", true),
            new EntryDto("USER", admin.getId(), "rw", true))).isEqualTo(200);
        assertThat(nodes.findById(leaf.getId()).orElseThrow().getOwner().getId()).isEqualTo(bob.getId());
    }

    private User member() {
        return users.save(User.create("legacy-" + UUID.randomUUID(), "成员", "unused", User.Role.MEMBER));
    }

    private SessionPrincipal principal(User user) {
        return new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), null);
    }

    private boolean can(Node node, char perm) {
        return acl.hasPermission(reader, node.getId(), perm);
    }

    private void seed(Node node, EntryDto... rules) {
        for (var rule : rules) {
            entries.save(AclEntry.of(node, AclEntry.PrincipalType.valueOf(rule.principalType()),
                rule.principalId(), rule.perms(), rule.inherit()));
        }
    }

    private int replace(Node node, EntryDto... rules) throws Exception {
        return request(put("/api/v1/nodes/{id}/acl", node.getId()), rules);
    }

    private int request(MockHttpServletRequestBuilder request, Object body) throws Exception {
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        return mvc.perform(request.header("Cookie", cookie).header("X-CSRF", csrf))
            .andReturn().getResponse().getStatus();
    }
}
