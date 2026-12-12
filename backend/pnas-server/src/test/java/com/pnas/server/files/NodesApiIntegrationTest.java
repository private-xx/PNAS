package com.pnas.server.files;

import com.jayway.jsonpath.JsonPath;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.iam.AclRepository;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.AclEntry;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** files REST API:两用户隔离、回收站往返、Range 下载(FR-FS-01/02/03、NFR-SEC-03)。 */
@AutoConfigureMockMvc
class NodesApiIntegrationTest extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired UploadService uploads;
    @Autowired FilesService files;
    @Autowired NodeRepository nodes;
    @Autowired AclRepository entries;

    private record Auth(UUID id, String cookie, String csrf) {}

    private Auth login(String username, String password) throws Exception {
        var res = mvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
            .andExpect(status().isOk())
            .andReturn();
        return new Auth(users.findByUsername(username).orElseThrow().getId(),
            res.getResponse().getHeader("Set-Cookie").split(";")[0],
            res.getResponse().getHeader("X-CSRF-Token"));
    }

    /** 经 API 建目录,返回响应体 JSON(含 id 与 parentId)。 */
    private String createDirJson(Auth auth, UUID parentId, String name) throws Exception {
        String body = "{\"parentId\":" + (parentId == null ? "null" : "\"" + parentId + "\"")
            + ",\"name\":\"" + name + "\"}";
        var res = mvc.perform(post("/api/v1/nodes")
                .header("Cookie", auth.cookie()).header("X-CSRF", auth.csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk())
            .andReturn();
        return res.getResponse().getContentAsString();
    }

    /** 经管理员创建成员并登录,返回其会话。 */
    private Auth newMember(Auth admin) throws Exception {
        String name = "iso-bob-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(post("/api/v1/users")
                .header("Cookie", admin.cookie()).header("X-CSRF", admin.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + name + "\",\"displayName\":\"Bob\",\"password\":\"secret123\"}"))
            .andExpect(status().isOk());
        return login(name, "secret123");
    }

    @Test
    void memberCannotMutateForeignNodes() throws Exception {
        var admin = login("admin", "admin-secret");
        String created = createDirJson(admin, null, "隔离-写-" + UUID.randomUUID());
        String adminHomeId = JsonPath.read(created, "$.parentId");
        String nodeId = JsonPath.read(created, "$.id");
        var bob = newMember(admin);

        // 在他人目录下建目录 → 403
        mvc.perform(post("/api/v1/nodes")
                .header("Cookie", bob.cookie()).header("X-CSRF", bob.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parentId\":\"" + adminHomeId + "\",\"name\":\"越权目录\"}"))
            .andExpect(status().isForbidden());

        // 改名 / 删除他人节点 → 403
        mvc.perform(patch("/api/v1/nodes/{id}", nodeId)
                .header("Cookie", bob.cookie()).header("X-CSRF", bob.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"越权改名\"}"))
            .andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/nodes/{id}", nodeId)
                .header("Cookie", bob.cookie()).header("X-CSRF", bob.csrf()))
            .andExpect(status().isForbidden());

        // 管理员删除后,成员也不能恢复 → 403
        mvc.perform(delete("/api/v1/nodes/{id}", nodeId)
                .header("Cookie", admin.cookie()).header("X-CSRF", admin.csrf()))
            .andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/nodes/{id}/restore", nodeId)
                .header("Cookie", bob.cookie()).header("X-CSRF", bob.csrf()))
            .andExpect(status().isForbidden());

        // 他人文件:版本查询也应 403(目录本身无版本,属 400,故这里用文件验证权限)
        var adminUser = users.findByUsername("admin").orElseThrow();
        UUID uploadId = uploads.start(adminUser, UUID.fromString(adminHomeId),
            "负向-" + UUID.randomUUID() + ".txt", 0);
        var file = uploads.complete(adminUser.getId(), uploadId);
        mvc.perform(get("/api/v1/nodes/{id}/versions", file.nodeId()).header("Cookie", bob.cookie()))
            .andExpect(status().isForbidden());
    }

    @Test
    void listedHomeIsIsolatedBetweenUsers() throws Exception {
        var admin = login("admin", "admin-secret");
        createDirJson(admin, null, "隔离-文件-" + UUID.randomUUID());

        String bobName = "iso-bob-" + UUID.randomUUID().toString().substring(0, 6);
        mvc.perform(post("/api/v1/users")
                .header("Cookie", admin.cookie()).header("X-CSRF", admin.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + bobName + "\",\"displayName\":\"Bob\",\"password\":\"secret123\"}"))
            .andExpect(status().isOk());
        var bob = login(bobName, "secret123");

        // bob 的根目录里看不到 admin 的目录
        String bobList = mvc.perform(get("/api/v1/nodes").header("Cookie", bob.cookie()))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(bobList).doesNotContain("隔离-文件-");
    }

    @Test
    void trashThenRestoreRoundTrip() throws Exception {
        var admin = login("admin", "admin-secret");
        String created = createDirJson(admin, null, "回收站-目录-" + UUID.randomUUID());
        String dirId = JsonPath.read(created, "$.id");

        mvc.perform(delete("/api/v1/nodes/{id}", dirId)
                .header("Cookie", admin.cookie()).header("X-CSRF", admin.csrf()))
            .andExpect(status().isNoContent());

        String trash = mvc.perform(get("/api/v1/nodes").param("trash", "true")
                .header("Cookie", admin.cookie()))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(trash).contains(dirId);

        mvc.perform(post("/api/v1/nodes/{id}/restore", dirId)
                .header("Cookie", admin.cookie()).header("X-CSRF", admin.csrf()))
            .andExpect(status().isOk());

        String trashAfter = mvc.perform(get("/api/v1/nodes").param("trash", "true")
                .header("Cookie", admin.cookie()))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(trashAfter).doesNotContain(dirId);
    }

    @Test
    void listingFileAsParentReturnsBadRequest() throws Exception {
        var admin = login("admin", "admin-secret");
        var owner = users.findByUsername("admin").orElseThrow();
        var home = files.ensureUserHome(owner);
        UUID fileId = uploadEmptyFile(owner, home.getId(), "not-dir-" + UUID.randomUUID() + ".txt");

        mvc.perform(get("/api/v1/nodes").param("parentId", fileId.toString())
                .header("Cookie", admin.cookie()))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("parent_not_directory"));
    }

    @Test
    void homeCannotBeTrashed() throws Exception {
        var member = newMember(login("admin", "admin-secret"));
        String created = createDirJson(member, null, "保留根目录");
        String homeId = JsonPath.read(created, "$.parentId");

        mvc.perform(delete("/api/v1/nodes/{id}", homeId)
                .header("Cookie", member.cookie()).header("X-CSRF", member.csrf()))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("bad_request"))
            .andExpect(jsonPath("$.message").value("不能删除根目录"));

        mvc.perform(get("/api/v1/nodes").param("parentId", homeId)
                .header("Cookie", member.cookie()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].name").value("保留根目录"));
    }

    @Test
    void restoreKeepsIndependentTrash() throws Exception {
        var admin = login("admin", "admin-secret");
        var owner = newMember(admin);
        var reader = newMember(admin);
        UUID parentId = dir(owner, null, "资料");
        UUID middle = dir(owner, parentId, "中间层");
        UUID child = dir(owner, middle, "独立删除");
        grant(parentId, reader, "r");
        trashFile(owner, child);
        var batch = nodes.findById(child).orElseThrow().getTrashedAt();
        assertThat(batch).isNotNull();
        trashFile(owner, child); // 重试不另起删除批次
        trashFile(owner, parentId);
        List<UUID> trashIds = trashIds(owner);
        assertThat(trashIds).containsExactly(parentId);
        assertThat(nodes.findById(middle).orElseThrow().getTrashedAt()).isNull();
        restore(owner, child).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/nodes/shared-with-me").header("Cookie", reader.cookie()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));

        dir(owner, null, "资料");
        dir(owner, null, "资料 (restored)");
        restore(owner, parentId).andExpect(status().isOk())
            .andExpect(jsonPath("$.name").value("资料 (restored 2)"));
        assertThat(trashIds(owner)).containsExactly(child);
        assertThat(nodes.findById(child).orElseThrow().getTrashedAt()).isEqualTo(batch);
        mvc.perform(get("/api/v1/nodes/shared-with-me").header("Cookie", reader.cookie()))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(parentId.toString()));
        restore(admin, child).andExpect(status().isOk());
    }

    @Test
    void collaboratorCanTrashInsideShareButCannotRestoreEvenWithParentWrite() throws Exception {
        var admin = login("admin", "admin-secret");
        var owner = newMember(admin);
        var member = newMember(admin);
        UUID root = dir(owner, null, "共享");
        UUID child = dir(owner, root, "待删");
        dir(owner, child, "继承");
        grant(root, member, "rwd");
        forbiddenTrash(member, root);
        trashFile(member, child);
        assertThat(trashIds(member)).isEmpty();
        assertThat(trashIds(admin)).doesNotContain(child);
        assertThat(trashIds(owner)).containsExactly(child);
        restore(member, child).andExpect(status().isForbidden());
        restore(owner, child).andExpect(status().isOk());
    }

    @Test
    void collaboratorCannotTrashAcrossEntryOrDescendantAcl() throws Exception {
        var admin = login("admin", "admin-secret");
        var owner = newMember(admin);
        var member = newMember(admin);
        UUID root = dir(owner, null, "共享");
        UUID branch = dir(owner, root, "子树");
        UUID nested = dir(owner, branch, "独立授权");
        grant(root, member, "rwd");
        grant(nested, admin, "r");
        forbiddenTrash(member, branch);
        UUID outside = dir(owner, null, "无共享入口");
        grant(outside, member, "d");
        forbiddenTrash(member, outside);
        UUID denied = dir(owner, root, "受限");
        grant(dir(owner, denied, "不可读"), member, "-");
        forbiddenTrash(member, denied);
        UUID deleteOnly = dir(owner, root, "只删不读");
        dir(owner, deleteOnly, "后代继承了删除但没有读权限");
        grant(deleteOnly, member, "d");
        forbiddenTrash(member, deleteOnly);
        UUID writable = dir(owner, null, "可写不可删");
        grant(writable, member, "rw");
        forbiddenTrash(member, dir(owner, writable, "内容"));
        assertThat(trashIds(owner)).isEmpty();
    }

    @Test
    void legacyOwnerNeedsWritableOriginalParentToListAndRestore() throws Exception {
        var admin = login("admin", "admin-secret");
        var owner = newMember(admin);
        UUID parent = dir(admin, null, "旧共享-" + UUID.randomUUID());
        UUID child = dir(admin, parent, "旧属主");
        var node = nodes.findById(child).orElseThrow();
        node.setOwner(users.findById(owner.id()).orElseThrow());
        nodes.save(node);
        trashFile(owner, child);
        restore(owner, child).andExpect(status().isForbidden());
        assertThat(trashIds(owner)).isEmpty();
        grant(parent, owner, "rw");
        assertThat(trashIds(owner)).containsExactly(child);
        restore(owner, child).andExpect(status().isOk());
    }

    @Test
    void backupAndDeviceRootsCannotBeTrashed() throws Exception {
        var owner = newMember(login("admin", "admin-secret"));
        String device = mvc.perform(post("/api/v1/devices")
                .header("Cookie", owner.cookie()).header("X-CSRF", owner.csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"设备\",\"platform\":\"MAC\"}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        UUID backup = dir(owner, null, "自动备份");
        UUID root = dir(owner, backup, JsonPath.read(device, "$.device.id"));
        forbiddenTrash(owner, backup);
        forbiddenTrash(owner, root);
    }

    private UUID dir(Auth owner, UUID parent, String name) throws Exception {
        return UUID.fromString(JsonPath.read(createDirJson(owner, parent, name), "$.id"));
    }

    private void grant(UUID node, Auth member, String perms) {
        entries.save(AclEntry.of(nodes.findById(node).orElseThrow(), AclEntry.PrincipalType.USER, member.id(), perms, true));
    }

    private List<UUID> trashIds(Auth owner) throws Exception {
        String json = mvc.perform(get("/api/v1/nodes").param("trash", "true").header("Cookie", owner.cookie()))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.<List<String>>read(json, "$[*].id").stream().map(UUID::fromString).toList();
    }

    private ResultActions restore(Auth auth, UUID node) throws Exception {
        return mvc.perform(post("/api/v1/nodes/{id}/restore", node)
            .header("Cookie", auth.cookie()).header("X-CSRF", auth.csrf()));
    }

    private void forbiddenTrash(Auth auth, UUID node) throws Exception {
        mvc.perform(delete("/api/v1/nodes/{id}", node)
                .header("Cookie", auth.cookie()).header("X-CSRF", auth.csrf()))
            .andExpect(status().isForbidden());
    }

    @Test
    void repeatedRestoreConflictsUseUniqueNames() throws Exception {
        var admin = login("admin", "admin-secret");
        var owner = users.findByUsername("admin").orElseThrow();
        String created = createDirJson(admin, null, "恢复重名-" + UUID.randomUUID());
        UUID parentId = UUID.fromString(JsonPath.read(created, "$.id"));
        UUID first = uploadEmptyFile(owner, parentId, "a.txt");
        trashFile(admin, first);
        UUID second = uploadEmptyFile(owner, parentId, "a.txt");

        mvc.perform(post("/api/v1/nodes/{id}/restore", first)
                .header("Cookie", admin.cookie()).header("X-CSRF", admin.csrf()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.name").value("a.txt (restored)"));

        trashFile(admin, second);
        uploadEmptyFile(owner, parentId, "a.txt");

        mvc.perform(post("/api/v1/nodes/{id}/restore", second)
                .header("Cookie", admin.cookie()).header("X-CSRF", admin.csrf()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.name").value("a.txt (restored 2)"));

        mvc.perform(get("/api/v1/audit").param("action", "NODE_RESTORE")
                .header("Cookie", admin.cookie()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[?(@.resourceId == '%s')].detail".formatted(second))
                .value(org.hamcrest.Matchers.contains(Map.of())));
    }

    private UUID uploadEmptyFile(User owner, UUID parentId, String name) {
        UUID uploadId = uploads.start(owner, parentId, name, 0);
        return uploads.complete(owner.getId(), uploadId).nodeId();
    }

    private void trashFile(Auth auth, UUID fileId) throws Exception {
        mvc.perform(delete("/api/v1/nodes/{id}", fileId)
                .header("Cookie", auth.cookie()).header("X-CSRF", auth.csrf()))
            .andExpect(status().isNoContent());
    }

    @Test
    void rangeDownloadReturnsPartialContent() throws Exception {
        var admin = login("admin", "admin-secret");
        var adminUser = users.findByUsername("admin").orElseThrow();
        var home = files.ensureUserHome(adminUser);

        byte[] content = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        UUID uploadId = uploads.start(adminUser, home.getId(),
            "range-" + UUID.randomUUID() + ".txt", content.length);
        uploads.acceptChunk(adminUser.getId(), uploadId, 0, new ByteArrayInputStream(content),
            Sha256.hex(content));
        var done = uploads.complete(adminUser.getId(), uploadId);

        var res = mvc.perform(get("/api/v1/nodes/{id}/content", done.nodeId())
                .header("Cookie", admin.cookie())
                .header("Range", "bytes=4-7"))
            .andExpect(status().isPartialContent())
            .andExpect(header().string("Content-Range", "bytes 4-7/16"))
            .andExpect(request().asyncStarted())
            .andReturn();
        assertThat(res.getAsyncResult(5000)).isNull();
        assertThat(res.getResponse().getContentAsByteArray())
            .isEqualTo("4567".getBytes(StandardCharsets.UTF_8));
    }
}
