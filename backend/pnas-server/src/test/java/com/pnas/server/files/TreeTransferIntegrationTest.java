package com.pnas.server.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.AclService.EntryDto;
import com.pnas.server.iam.GroupService;
import com.pnas.server.iam.UserService;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc
class TreeTransferIntegrationTest extends AbstractIntegrationTest {
    @Value("${pnas.data-dir}") Path dataDir;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired FilesService files;
    @Autowired UploadService uploads;
    @Autowired NodeRepository nodes;
    @Autowired FileVersionRepository versions;
    @Autowired VersionWriter writer;
    @Autowired UserService users;
    @Autowired GroupService groups;
    @Autowired AclService acl;
    @Autowired JdbcTemplate jdbc;

    private record Actor(User user, SessionPrincipal me, String cookie, String csrf) {
        UUID id() { return user.getId(); }
    }

    private Actor owner, member;
    private UUID home, shared, left, right;
    private EntryDto grant;

    private Actor actor(String label) throws Exception {
        User user = users.createMember("transfer-" + UUID.randomUUID(), label, "secret123");
        var response = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", user.getUsername(), "password", "secret123"))))
            .andExpect(status().isOk()).andReturn().getResponse();
        return new Actor(user, new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), UUID.randomUUID()),
            response.getHeader("Set-Cookie").split(";")[0], response.getHeader("X-CSRF-Token"));
    }

    @BeforeEach
    void setup() throws Exception {
        owner = actor("甲");
        member = actor("乙");
        home = files.homeOf(owner.me()).getId();
        shared = dir(home, "共享");
        left = dir(shared, "左");
        right = dir(shared, "右");
        grant = new EntryDto("USER", member.id(), "rwd", true);
        acl.setAcl(owner.me(), shared, List.of(grant));
    }

    private UUID dir(UUID parent, String name) {
        return files.createDir(owner.me(), parent, name).id();
    }

    private UUID upload(Actor actor, UUID parent, String name, byte value) {
        byte[] bytes = {value};
        UUID session = uploads.start(actor.user(), parent, name, bytes.length);
        uploads.acceptChunk(actor.id(), session, 0, new ByteArrayInputStream(bytes), Sha256.hex(bytes));
        return uploads.complete(actor.id(), session).nodeId();
    }

    private ResultActions transfer(Actor actor, String operation, UUID source, UUID dest, String name) throws Exception {
        var body = new HashMap<String, Object>();
        if (dest != null) body.put("destParentId", dest);
        if (name != null) body.put("name", name);
        return mvc.perform(post("/api/v1/nodes/{id}/{operation}", source, operation)
            .header("Cookie", actor.cookie()).header("X-CSRF", actor.csrf())
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)));
    }

    private UUID result(ResultActions request) throws Exception {
        var body = request.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        return UUID.fromString(json.readTree(body).path("id").asText());
    }

    private UUID child(UUID parent, String name) {
        return nodes.findByParentIdAndNameAndTrashedAtIsNull(parent, name).orElseThrow().getId();
    }

    private List<Map<String, Object>> tree() {
        return jdbc.queryForList("select id, parent_id, name, owner_id, trashed_at from nodes order by id");
    }

    private int count(String sql, Object... params) {
        return jdbc.queryForObject(sql, Integer.class, params);
    }

    private long blobCount() throws IOException {
        try (var paths = Files.walk(dataDir.resolve("blobs"))) {
            return paths.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void moveKeepsIdentityCopyStartsAtOne() throws Exception {
        UUID source = dir(left, "源");
        UUID nested = dir(source, "深层");
        UUID file = upload(owner, nested, "影片", (byte) 1);
        upload(owner, nested, "影片", (byte) 2);
        UUID removed = dir(source, "已删");
        dir(removed, "未单独删除");
        files.trash(owner.me(), removed);
        acl.setAcl(owner.me(), source, List.of(grant));
        jdbc.update("insert into playback_progress(user_id, node_id, position_sec) values (?, ?, 7)", owner.id(), file);
        jdbc.update("insert into stream_tickets(token_hash, user_id, node_id, expires_at) values (?, ?, ?, now())",
            UUID.randomUUID().toString(), owner.id(), file);
        var history = files.listVersions(owner.me(), file);
        long blobCountBefore = blobCount();
        assertThat(result(transfer(owner, "move", source, right, "移后"))).isEqualTo(source);
        assertThat(child(right, "移后")).isEqualTo(source);
        assertThat(nodes.findById(source).orElseThrow().getOwner().getId()).isEqualTo(owner.id());
        assertThat(child(nested, "影片")).isEqualTo(file);
        assertThat(files.listVersions(owner.me(), file)).hasSize(2).isEqualTo(history);
        assertThat(count("select count(*) from acl_entries where node_id=? and principal_id=?", source, member.id())).isOne();

        UUID copy = result(transfer(member, "copy", source, left, null));
        assertThat(copy).isNotEqualTo(source).isEqualTo(child(left, "移后"));
        UUID sub = child(copy, "深层");
        UUID copiedFile = child(sub, "影片");
        assertThat(sub).isNotEqualTo(nested);
        assertThat(copiedFile).isNotEqualTo(file);
        assertThat(count("select count(*) from nodes where parent_id=?", copy)).isOne();
        assertThat(count("select count(*) from nodes where id in (?,?,?) and owner_id=?", copy, sub, copiedFile, owner.id())).isEqualTo(3);
        assertThat(count("select count(*) from acl_entries where node_id in (?,?,?)", copy, sub, copiedFile)).isZero();
        assertThat(count("select count(*) from playback_progress where node_id=?", copiedFile)).isZero();
        assertThat(count("select count(*) from stream_tickets where node_id=?", copiedFile)).isZero();
        var copyVersions = files.listVersions(owner.me(), copiedFile).stream().map(FilesService.VersionDto::versionNo).toList();
        assertThat(copyVersions).containsExactly(1);
        var version = versions.findTopByNodeIdOrderByVersionNoDesc(copiedFile).orElseThrow();
        assertThat(version.getCreatedBy().getId()).isEqualTo(member.id());
        assertThat(writer.from(version)).isEqualTo(writer.from(versions.findTopByNodeIdOrderByVersionNoDesc(file).orElseThrow()));
        long blobCountAfter = blobCount();
        assertThat(blobCountAfter).isEqualTo(blobCountBefore);
        assertThat(count("select count(*) from jobs where type='media.scan' and payload->>'versionId'=?", version.getId().toString())).isOne();
        assertThat(count("select count(*) from audit_events where actor_id=? and action='NODE_COPY' and resource_id=?",
            member.id(), copy.toString())).isOne();
        UUID personal = result(transfer(member, "copy", file, files.homeOf(member.me()).getId(), "私有副本"));
        assertThat(nodes.findById(personal).orElseThrow().getOwner().getId()).isEqualTo(member.id());
    }

    @Test
    void invalidDestinationsDoNotAlterTree() throws Exception {
        UUID source = dir(left, "同名");
        UUID sub = dir(source, "子");
        dir(right, "同名");
        UUID other = files.homeOf(member.me()).getId();
        acl.setAcl(member.me(), other, List.of(new EntryDto("USER", owner.id(), "rw", true)));
        var treeBefore = tree();
        for (String op : List.of("move", "copy")) {
            transfer(owner, op, source, right, null).andExpect(status().isConflict());
            transfer(owner, op, source, source, "新名").andExpect(status().isBadRequest());
            transfer(owner, op, source, sub, null).andExpect(status().isBadRequest());
            transfer(owner, op, home, other, null).andExpect(status().isForbidden());
            transfer(owner, op, source, right, "../无效").andExpect(status().isBadRequest());
            transfer(owner, op, source, null, null).andExpect(status().isBadRequest());
            transfer(owner, op, UUID.randomUUID(), right, null).andExpect(status().isNotFound());
        }
        transfer(owner, "move", source, other, null).andExpect(status().isForbidden());
        var treeAfter = tree();
        assertThat(treeAfter).isEqualTo(treeBefore);
    }

    @Test
    void copyRejectsInvalidLegacyDescendantWithoutPartialResults() throws Exception {
        UUID source = dir(left, "资料");
        UUID invalid = upload(owner, dir(source, "深层"), "历史文件", (byte) 1);
        jdbc.update("update nodes set name=? where id=?", "bad/name", invalid);
        var treeBefore = tree();
        var response = transfer(member, "copy", source, right, null).andExpect(status().isBadRequest())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(response).doesNotContain("bad/name", invalid.toString());
        assertThat(tree()).isEqualTo(treeBefore);
    }

    @Test
    void legacyBoundariesCannotBeMovedOrCreated() throws Exception {
        UUID legacy = dir(left, "旧属主");
        UUID clean = dir(right, "正常");
        // 模拟旧数据：操作者有权写入该目录，仍不能把普通目录变成新的异属主边界。
        acl.setAcl(owner.me(), legacy, List.of(new EntryDto("USER", owner.id(), "rw", true)));
        jdbc.update("update nodes set owner_id=? where id=?", member.id(), legacy);
        var treeBefore = tree();
        transfer(owner, "move", clean, legacy, null).andExpect(status().isConflict());
        transfer(member, "move", legacy, right, null).andExpect(status().isConflict());
        transfer(owner, "move", left, right, null).andExpect(status().isConflict());
        assertThat(tree()).isEqualTo(treeBefore);
        files.trash(member.me(), legacy);
        transfer(owner, "move", left, right, null).andExpect(status().isConflict());
    }

    @Test
    void collaboratorNeedsSameEntryAndInheritedRulesForAllSubjects() throws Exception {
        UUID source = dir(left, "整理");
        UUID child = dir(source, "子");
        UUID group = groups.create("读者-" + UUID.randomUUID()).id();
        var read = new EntryDto("GROUP", group, "r", true);
        var deny = new EntryDto("GROUP", group, "-", true);
        var treeBefore = tree();
        acl.setAcl(owner.me(), right, List.of(read));
        transfer(member, "move", source, right, null).andExpect(status().isForbidden());
        acl.setAcl(owner.me(), left, List.of(deny));
        transfer(member, "move", source, right, null).andExpect(status().isForbidden());
        acl.setAcl(owner.me(), left, List.of(grant));
        acl.setAcl(owner.me(), right, List.of(grant));
        transfer(member, "move", source, right, null).andExpect(status().isForbidden());
        transfer(member, "move", left, right, null).andExpect(status().isForbidden());
        acl.setAcl(owner.me(), left, List.of(read));
        acl.setAcl(owner.me(), right, List.of(read));
        acl.setAcl(owner.me(), child, List.of(deny));
        transfer(member, "move", source, right, null).andExpect(status().isForbidden());
        assertThat(tree()).isEqualTo(treeBefore);
        acl.setAcl(owner.me(), child, List.of());
        assertThat(result(transfer(member, "move", source, right, null))).isEqualTo(source);
        assertThat(count("select count(*) from audit_events where actor_id=? and action='NODE_MOVE' and resource_id=?",
            member.id(), source.toString())).isOne();
    }

    @Test
    void movingOneFileRequiresReadDeleteAndBothWritableParentsButNotFileWrite() throws Exception {
        UUID file = upload(owner, left, "整理", (byte) 3);
        var treeBefore = tree();
        for (String insufficient : List.of("r", "d")) {
            acl.setAcl(owner.me(), file, List.of(new EntryDto("USER", member.id(), insufficient, false)));
            transfer(member, "move", file, right, null).andExpect(status().isForbidden());
        }
        acl.setAcl(owner.me(), file, List.of(new EntryDto("USER", member.id(), "rd", false)));
        for (UUID parent : List.of(left, right)) {
            acl.setAcl(owner.me(), parent, List.of(new EntryDto("USER", member.id(), "r", false)));
            transfer(member, "move", file, right, null).andExpect(status().isForbidden());
            acl.setAcl(owner.me(), parent, List.of());
        }
        assertThat(tree()).isEqualTo(treeBefore);
        assertThat(result(transfer(member, "move", file, right, null))).isEqualTo(file);
        assertThat(acl.hasPermission(member.me(), file, 'w')).isFalse();
    }

    @Test
    void scopeComparesPermissionSetsAndKeepsPriorityOfInheritedLevels() throws Exception {
        UUID source = dir(left, "资料");
        UUID group = groups.create("共享组-" + UUID.randomUUID()).id();
        var groupGrant = new EntryDto("GROUP", group, "rw", true);
        var userGrant = new EntryDto("USER", owner.id(), "r", true);
        UUID deeper = dir(right, "内层");
        acl.setAcl(owner.me(), left, List.of(groupGrant, userGrant));
        acl.setAcl(owner.me(), right, List.of(groupGrant));
        acl.setAcl(owner.me(), deeper, List.of(userGrant));
        transfer(member, "move", source, deeper, null).andExpect(status().isForbidden());
        acl.setAcl(owner.me(), deeper, List.of(new EntryDto("USER", owner.id(), "-", false)));
        acl.setAcl(owner.me(), right, List.of(userGrant, new EntryDto("GROUP", group, "wr", true)));
        assertThat(result(transfer(member, "move", source, deeper, null))).isEqualTo(source);
    }

    @Test
    void lateMissingVersionRollsBackCopiedNodesVersionsAndEvents() throws Exception {
        UUID source = dir(left, "资料");
        upload(owner, source, "正常", (byte) 1);
        UUID nested = dir(source, "深层");
        jdbc.update("insert into nodes(parent_id, owner_id, kind, name) values (?, ?, 'FILE', '无版本')", nested, owner.id());
        var treeBefore = tree();
        long versionCount = versions.count();
        int jobCount = count("select count(*) from jobs");
        transfer(member, "copy", source, right, null).andExpect(status().isConflict());
        assertThat(tree()).isEqualTo(treeBefore);
        assertThat(versions.count()).isEqualTo(versionCount);
        assertThat(count("select count(*) from jobs")).isEqualTo(jobCount);
    }

    @Test
    void unreadableDescendantRejectsWholeSelectionWithoutDisclosure() throws Exception {
        UUID source = dir(left, "资料");
        upload(owner, source, "可读", (byte) 1);
        UUID hidden = dir(dir(source, "下级"), "秘密名称");
        acl.setAcl(owner.me(), hidden, List.of(new EntryDto("USER", member.id(), "-", true)));
        var treeBefore = tree();
        for (String op : List.of("copy", "move")) {
            var response = transfer(member, op, source, right, null).andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(response).doesNotContain("秘密名称", hidden.toString());
        }
        assertThat(tree()).isEqualTo(treeBefore);
    }

    @Test
    void retryAfterMoveRechecksNewParentEvenWhenFileAndOldParentStillWritable() throws Exception {
        UUID session = uploads.start(member.user(), left, "原文件", 0);
        var completed = uploads.complete(member.id(), session);
        UUID file = completed.nodeId();
        acl.setAcl(owner.me(), file, List.of(grant));
        assertThat(result(transfer(owner, "move", file, right, null))).isEqualTo(file);
        assertThat(uploads.complete(member.id(), session)).isEqualTo(completed);
        acl.setAcl(owner.me(), right, List.of(new EntryDto("USER", member.id(), "r", true)));
        assertThat(acl.hasPermission(member.me(), file, 'w')).isTrue();
        assertThat(acl.hasPermission(member.me(), left, 'w')).isTrue();
        assertThatThrownBy(() -> uploads.complete(member.id(), session)).isInstanceOfSatisfying(BusinessException.class,
            ex -> assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(files.listVersions(owner.me(), file)).hasSize(1);
        assertThat(nodes.findByParentIdAndNameAndTrashedAtIsNull(left, "原文件")).isEmpty();
    }

    private UUID library(UUID root) {
        return jdbc.queryForObject("insert into libraries(name, root_node_id, type) values (?, ?, 'MOVIE') returning id",
            UUID.class, UUID.randomUUID().toString(), root);
    }

    private int scans(UUID library) {
        return count("select count(*) from jobs where type='library.scan' and payload->>'libraryId'=?", library.toString());
    }

    @Test
    void refreshesOnlyAffectedLibraries() throws Exception {
        UUID oldLibrary = library(left), newLibrary = library(right), common = library(shared);
        UUID unrelated = library(dir(home, "无关"));
        UUID file = upload(owner, dir(left, "子"), "片名", (byte) 1);
        result(transfer(member, "move", file, right, null));
        assertThat(scans(oldLibrary)).isOne();
        assertThat(scans(newLibrary)).isOne();
        assertThat(scans(common)).isOne();
        files.rename(member.me(), file, "新片名");
        result(transfer(member, "copy", file, left, null));
        assertThat(scans(oldLibrary)).isEqualTo(2);
        assertThat(scans(newLibrary)).isEqualTo(2);
        assertThat(scans(common)).isEqualTo(3);
        assertThat(scans(unrelated)).isZero();
    }

    @Test
    void crossMovesDoNotCycle() throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> crossMove(start, left, right));
            var b = pool.submit(() -> crossMove(start, right, left));
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(200, 400);
        }
        for (UUID node : List.of(left, right)) {
            assertThat(nodes.findAncestorChainIds(node)).doesNotHaveDuplicates().endsWith(shared, home);
        }
    }

    private int crossMove(CyclicBarrier start, UUID from, UUID to) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        return transfer(owner, "move", from, to, null).andReturn().getResponse().getStatus();
    }
}
