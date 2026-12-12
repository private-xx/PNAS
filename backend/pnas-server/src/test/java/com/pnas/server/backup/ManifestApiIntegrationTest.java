package com.pnas.server.backup;

import com.jayway.jsonpath.JsonPath;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.UploadService;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclRepository;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.GroupService;
import com.pnas.server.iam.ShareService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.iam.domain.AclEntry;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc
class ManifestApiIntegrationTest extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired UploadService uploads;
    @Autowired FilesService files;
    @Autowired NodeRepository nodes;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService members;
    @Autowired AclService acl;
    @Autowired AclRepository entries;
    @Autowired GroupService groups;
    @Autowired ShareService shares;
    @Autowired ManifestService manifests;
    @Autowired BackupPathPolicy paths;

    private static final Instant MTIME = Instant.parse("2026-10-02T09:30:00Z");

    private record Ctx(String deviceId, String token) {}

    private record Auth(String cookie, String csrf) {}

    private Auth login(String user, String pass) throws Exception {
        var res = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + user + "\",\"password\":\"" + pass + "\"}"))
            .andReturn();
        return new Auth(res.getResponse().getHeader("Set-Cookie").split(";")[0],
            res.getResponse().getHeader("X-CSRF-Token"));
    }

    private Ctx createDevice() throws Exception {
        return createDevice("admin", "admin-secret");
    }

    private Ctx createDevice(String user, String pass) throws Exception {
        Auth auth = login(user, pass);
        String cookie = auth.cookie();
        String csrf = auth.csrf();
        String body = mvc.perform(post("/api/v1/devices")
                .header("Cookie", cookie).header("X-CSRF", csrf)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"man-" + UUID.randomUUID() + "\",\"platform\":\"MAC\"}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return new Ctx(JsonPath.read(body, "$.device.id"), JsonPath.read(body, "$.token"));
    }

    private User admin() {
        return users.findByUsername("admin").orElseThrow();
    }

    private SessionPrincipal principal(User user) {
        return new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), UUID.randomUUID());
    }

    /** 单块上传(内容 < 4 MiB)。 */
    private UploadService.Completed upload(User owner, UUID parentId, String name, byte[] content) {
        UUID uploadId = uploads.start(owner, parentId, name, content.length, MTIME);
        if (content.length > 0) {
            uploads.acceptChunk(owner.getId(), uploadId, 0,
                new ByteArrayInputStream(content), Sha256.hex(content));
        }
        return uploads.complete(owner.getId(), uploadId);
    }

    private String manifest(String token, String deviceId, String cursor, int limit) throws Exception {
        var req = get("/api/v1/backup/manifest").param("deviceId", deviceId).param("limit", String.valueOf(limit))
            .header("Authorization", "Bearer " + token);
        if (cursor != null) req = req.param("cursor", cursor);
        return mvc.perform(req).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** 首次调用创建 `home/自动备份/<deviceId>` 并返回设备备份根 id。 */
    private UUID rootOf(Ctx ctx) throws Exception {
        String first = manifest(ctx.token(), ctx.deviceId(), null, 50);
        return UUID.fromString(JsonPath.read(first, "$.rootNodeId"));
    }

    private void forbidden(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
            ex -> assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void onlyActualDeviceRootsAreProtectedFromOwnerRenameAndPurge() throws Exception {
        var alice = members.createMember("man-a-" + UUID.randomUUID(), "甲", "secret123");
        var me = principal(alice);
        var otherDevice = createDevice();
        UUID backup = files.createDir(me, null, "自动备份").id();
        UUID other = files.createDir(me, backup, otherDevice.deviceId()).id();
        assertThat(paths.classify(other)).isEqualTo(BackupPathPolicy.Zone.DESCENDANT);
        files.rename(me, other, "普通子目录");
        UUID root = rootOf(createDevice(alice.getUsername(), "secret123"));
        assertThat(paths.classify(root)).isEqualTo(BackupPathPolicy.Zone.DEVICE_ROOT);
        jdbc.update("update nodes set trashed_at = now() where id = ?", root);
        assertThat(files.listTrash(me).getFirst().capabilities()).doesNotContain("PERMANENT");
    }

    @Test
    void inheritedWriteCannotPrepopulateBackupRoot() {
        var alice = users.save(User.create("man-a-" + UUID.randomUUID(), "甲", "unused", User.Role.MEMBER));
        var bob = users.save(User.create("man-b-" + UUID.randomUUID(), "乙", "unused", User.Role.MEMBER));
        var me = principal(alice);
        UUID home = files.homeOf(me).getId();
        acl.setAcl(me, home, List.of(new AclService.EntryDto("USER", bob.getId(), "rw", true)));
        UUID prepared = files.createDir(me, home, "普通目录").id();
        forbidden(() -> files.rename(principal(bob), prepared, "自动备份"));
        forbidden(() -> files.createDir(principal(bob), home, "自动备份"));
        forbidden(() -> uploads.start(bob, home, "自动备份", 0));
    }

    @Test
    void backupAclCannotChangeManifest() throws Exception {
        var alice = members.createMember("man-a-" + UUID.randomUUID(), "甲", "secret123");
        var bob = members.createMember("man-b-" + UUID.randomUUID(), "乙", "secret123");
        var owner = principal(alice);
        var reader = principal(bob);
        var ctx = createDevice(alice.getUsername(), "secret123");
        UUID device = UUID.fromString(ctx.deviceId());
        UUID root = rootOf(ctx);
        UUID backup = nodes.findById(root).orElseThrow().getParent().getId();
        UUID home = files.homeOf(owner).getId();
        UUID folder = files.createDir(owner, root, "子目录").id();
        UUID file = upload(alice, folder, "照片", new byte[]{1}).nodeId();
        var before = manifests.page(owner, device, null, 50);
        assertThat(before.items()).hasSize(1);
        UUID group = groups.create("man-" + UUID.randomUUID()).id();
        groups.addMember(group, bob.getId());
        var writable = new AclService.EntryDto("USER", bob.getId(), "rwd", true);
        acl.setAcl(owner, home, List.of(writable));
        // 普通同名目录仍允许协作，真实备份区即使从私人根继承也不可写。
        UUID ordinary = files.createDir(owner, home, "普通").id();
        UUID sameName = files.createDir(owner, ordinary, "自动备份").id();
        acl.setAcl(owner, sameName, List.of(writable));
        files.createDir(reader, sameName, "允许");
        forbidden(() -> uploads.start(bob, folder, "照片", 0));
        forbidden(() -> acl.setAcl(owner, backup, List.of(writable)));
        forbidden(() -> acl.setAcl(owner, folder, List.of(new AclService.EntryDto("GROUP", group, "rd", true))));
        acl.setAcl(owner, root, List.of(new AclService.EntryDto("USER", bob.getId(), "r", true)));
        // 绕过新写入检查，模拟升级前已有的组授权与个人授权。
        entries.save(AclEntry.of(nodes.findById(folder).orElseThrow(), AclEntry.PrincipalType.GROUP, group, "rwd", true));
        entries.save(AclEntry.of(nodes.findById(file).orElseThrow(), AclEntry.PrincipalType.USER, bob.getId(), "rwd", true));
        forbidden(() -> files.createDir(reader, folder, "禁止"));
        forbidden(() -> uploads.start(bob, folder, "照片", 0));
        forbidden(() -> files.rename(reader, file, "改名"));
        forbidden(() -> files.trash(reader, file));
        assertThat(acl.hasPermission(reader, file, 'w')).isFalse();
        assertThat(acl.hasPermission(reader, folder, 'd')).isFalse();
        try (var stream = files.content(reader, file, 0, 1).stream()) {
            assertThat(stream.readAllBytes()).containsExactly(1);
        }
        assertThat(files.list(reader, folder, root).getFirst().capabilities()).containsExactlyInAnyOrder("READ", "COPY");
        assertThat(shares.roots(reader)).filteredOn(n -> n.id().equals(folder)).singleElement()
            .satisfies(n -> assertThat(n.capabilities()).containsExactlyInAnyOrder("READ", "COPY"));
        for (UUID id : List.of(backup, root)) {
            forbidden(() -> files.rename(owner, id, "改名"));
            forbidden(() -> files.trash(owner, id));
        }
        assertThat(files.list(owner, backup).getFirst().capabilities()).contains("UPLOAD", "CREATE")
            .doesNotContain("RENAME", "MOVE", "TRASH");
        Auth collaborator = login(bob.getUsername(), "secret123");
        UUID outside = files.createDir(owner, ordinary, "待整理").id();
        for (String op : List.of("move", "copy")) {
            transfer(collaborator, op, outside, folder).andExpect(status().isForbidden());
        }
        transfer(collaborator, "move", file, ordinary).andExpect(status().isForbidden());
        transfer(collaborator, "copy", file, ordinary).andExpect(status().isOk())
            .andExpect(jsonPath("$.name").value("照片"));
        Auth deviceOwner = login(alice.getUsername(), "secret123");
        for (UUID protectedRoot : List.of(backup, root)) {
            transfer(deviceOwner, "move", protectedRoot, ordinary).andExpect(status().isForbidden());
        }
        var after = manifests.page(owner, device, null, 50);
        assertThat(after.items()).isEqualTo(before.items());

        String bearer = "Bearer " + ctx.token();
        String started = mvc.perform(post("/api/v1/uploads").header("Authorization", bearer)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"destParentId\":\"" + folder + "\",\"filename\":\"agent.txt\",\"size\":1}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String uploadId = JsonPath.read(started, "$.uploadId");
        byte[] data = {9};
        mvc.perform(put("/api/v1/uploads/{id}/chunks/0", uploadId).header("Authorization", bearer)
                .header("X-Sha256", Sha256.hex(data)).content(data)).andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/uploads/{id}/complete", uploadId).header("Authorization", bearer))
            .andExpect(status().isOk());
        assertThat(manifest(ctx.token(), ctx.deviceId(), null, 50)).contains("agent.txt");
    }

    private ResultActions transfer(Auth auth, String operation, UUID source, UUID destination) throws Exception {
        return mvc.perform(post("/api/v1/nodes/{id}/{operation}", source, operation)
            .header("Cookie", auth.cookie()).header("X-CSRF", auth.csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"destParentId\":\"" + destination + "\"}"));
    }

    @Test
    void manifestIsSortedPagedAndCarriesChunkHashes() throws Exception {
        Ctx ctx = createDevice();
        // 首次调用创建备份根并返回 rootNodeId(空清单)
        String first = manifest(ctx.token(), ctx.deviceId(), null, 50);
        String rootId = JsonPath.read(first, "$.rootNodeId");
        assertThat(JsonPath.<List<?>>read(first, "$.items")).isEmpty();

        User admin = admin();
        var me = principal(admin);
        Node root = nodes.findById(UUID.fromString(rootId)).orElseThrow();
        UUID subId = files.createDir(me, root.getId(), "sub").id();
        Node sub = nodes.findById(subId).orElseThrow();

        byte[] a = "aaaa".getBytes(StandardCharsets.UTF_8);
        byte[] b = "bbbbbb".getBytes(StandardCharsets.UTF_8);
        for (var item : List.of(new Object[]{root, "b.txt", b},
                                new Object[]{root, "a.txt", a},
                                new Object[]{sub, "c.txt", a})) {
            var dir = (Node) item[0];
            upload(admin, dir.getId(), (String) item[1], (byte[]) item[2]);
        }

        String page1 = manifest(ctx.token(), ctx.deviceId(), null, 2);
        List<String> paths1 = JsonPath.read(page1, "$.items[*].relPath");
        assertThat(paths1).containsExactly("a.txt", "b.txt");
        String cursor = JsonPath.read(page1, "$.nextCursor");
        assertThat(cursor).isEqualTo("b.txt");

        String page2 = manifest(ctx.token(), ctx.deviceId(), cursor, 2);
        List<String> paths2 = JsonPath.read(page2, "$.items[*].relPath");
        assertThat(paths2).containsExactly("sub/c.txt");
        assertThat(JsonPath.<String>read(page2, "$.nextCursor")).isNull();

        assertThat(JsonPath.<String>read(page1, "$.items[0].sourceMtime"))
            .startsWith("2026-10-02T09:30:00");
        assertThat(JsonPath.<String>read(page1, "$.items[0].firstChunkSha"))
            .isEqualTo(Sha256.hex(a));
        assertThat(JsonPath.<String>read(page1, "$.items[0].lastChunkSha")).isNotNull();
        assertThat(JsonPath.<Integer>read(page1, "$.items[0].versionNo")).isEqualTo(1);
        assertThat(JsonPath.<String>read(page1, "$.items[0].manifestSha256")).isNotBlank();
    }

    @Test
    void otherUsersDeviceIs404() throws Exception {
        Ctx ctx = createDevice();
        String member = "man-u-" + UUID.randomUUID().toString().substring(0, 8);
        Auth admin = login("admin", "admin-secret");
        mvc.perform(post("/api/v1/users").contentType(MediaType.APPLICATION_JSON)
                .header("Cookie", admin.cookie()).header("X-CSRF", admin.csrf())
                .content("{\"username\":\"" + member + "\",\"displayName\":\"M\",\"password\":\"secret123\"}"))
            .andExpect(status().isOk());
        var mlogin = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + member + "\",\"password\":\"secret123\"}"))
            .andReturn();
        String cookie = mlogin.getResponse().getHeader("Set-Cookie").split(";")[0];
        mvc.perform(get("/api/v1/backup/manifest").param("deviceId", ctx.deviceId())
                .header("Cookie", cookie))
            .andExpect(status().isNotFound());
    }

    /** 排序键必须是 relPath,不能是 DFS 遍历顺序:`a.txt` 先于 `a/z.txt`。 */
    @Test
    void itemsAreSortedByRelPathNotByTraversalOrder() throws Exception {
        Ctx ctx = createDevice();
        UUID rootId = rootOf(ctx);
        User admin = admin();
        UUID dirA = files.createDir(principal(admin), rootId, "a").id();
        upload(admin, dirA, "z.txt", "zz".getBytes(StandardCharsets.UTF_8));
        upload(admin, rootId, "a.txt", "aa".getBytes(StandardCharsets.UTF_8));

        String body = manifest(ctx.token(), ctx.deviceId(), null, 50);
        // DFS 顺序是 a/z.txt → a.txt;排序后必须是 a.txt → a/z.txt。
        List<String> paths = JsonPath.read(body, "$.items[*].relPath");
        assertThat(paths).containsExactly("a.txt", "a/z.txt");
    }

    @Test
    void pagesThroughDeepPathsAndSharedPrefixesInCCollationOrder() throws Exception {
        Ctx ctx = createDevice();
        UUID rootId = rootOf(ctx);
        User admin = admin();
        var me = principal(admin);
        UUID a = files.createDir(me, rootId, "a").id();
        UUID b = files.createDir(me, a, "b").id();
        UUID c = files.createDir(me, b, "c").id();
        UUID d = files.createDir(me, c, "d").id();

        byte[] content = {1};
        upload(admin, d, "end.txt", content);
        upload(admin, rootId, "ab.txt", content);
        upload(admin, a, "b.txt", content);
        upload(admin, rootId, "a.txt", content);
        upload(admin, rootId, "𠀀.txt", content);
        upload(admin, rootId, "\uE000.txt", content);

        String first = manifest(ctx.token(), ctx.deviceId(), null, 2);
        assertThat(JsonPath.<List<String>>read(first, "$.items[*].relPath"))
            .containsExactly("a.txt", "a/b.txt");
        String firstCursor = JsonPath.read(first, "$.nextCursor");
        assertThat(firstCursor).isEqualTo("a/b.txt");

        String second = manifest(ctx.token(), ctx.deviceId(), firstCursor, 2);
        assertThat(JsonPath.<List<String>>read(second, "$.items[*].relPath"))
            .containsExactly("a/b/c/d/end.txt", "ab.txt");
        String secondCursor = JsonPath.read(second, "$.nextCursor");
        assertThat(secondCursor).isEqualTo("ab.txt");

        String third = manifest(ctx.token(), ctx.deviceId(), secondCursor, 1);
        assertThat(JsonPath.<List<String>>read(third, "$.items[*].relPath"))
            .containsExactly("\uE000.txt");
        String thirdCursor = JsonPath.read(third, "$.nextCursor");
        assertThat(thirdCursor).isEqualTo("\uE000.txt");

        String last = manifest(ctx.token(), ctx.deviceId(), thirdCursor, 1);
        assertThat(JsonPath.<List<String>>read(last, "$.items[*].relPath"))
            .containsExactly("𠀀.txt");
        assertThat(JsonPath.<String>read(last, "$.nextCursor")).isNull();
    }

    @Test
    void skipsFilesWithoutVersionsAndReturnsOnlyLatestVersion() throws Exception {
        Ctx ctx = createDevice();
        UUID rootId = rootOf(ctx);
        User admin = admin();
        Node root = nodes.findById(rootId).orElseThrow();
        nodes.save(Node.file(admin, root, "no-version.txt"));
        var original = upload(admin, rootId, "versioned.bin", new byte[]{1});

        byte[] first = new byte[4 * 1024 * 1024];
        byte[] last = {2};
        String firstSha = Sha256.hex(first);
        String lastSha = Sha256.hex(last);
        int size = first.length + last.length;
        UUID uploadId = uploads.start(admin, rootId, "versioned.bin", size, null);
        uploads.acceptChunk(admin.getId(), uploadId, 0, new ByteArrayInputStream(first), firstSha);
        uploads.acceptChunk(admin.getId(), uploadId, 1, new ByteArrayInputStream(last), lastSha);
        uploads.complete(admin.getId(), uploadId);

        String body = manifest(ctx.token(), ctx.deviceId(), null, 50);
        assertThat(JsonPath.<List<String>>read(body, "$.items[*].relPath"))
            .containsExactly("versioned.bin");
        assertThat(JsonPath.<String>read(body, "$.items[0].nodeId")).isEqualTo(original.nodeId().toString());
        assertThat(JsonPath.<Integer>read(body, "$.items[0].versionNo")).isEqualTo(2);
        assertThat(JsonPath.<Integer>read(body, "$.items[0].size")).isEqualTo(size);
        assertThat(JsonPath.<String>read(body, "$.items[0].sourceMtime")).isNull();
        assertThat(JsonPath.<String>read(body, "$.items[0].firstChunkSha")).isEqualTo(firstSha);
        assertThat(JsonPath.<String>read(body, "$.items[0].lastChunkSha")).isEqualTo(lastSha);
        assertThat(JsonPath.<String>read(body, "$.items[0].manifestSha256"))
            .isEqualTo(Sha256.hex((firstSha + lastSha).getBytes(StandardCharsets.UTF_8)));
        assertThat(JsonPath.<String>read(body, "$.nextCursor")).isNull();
    }

    /** 回收站中的文件与目录(含其子文件)都不应出现在清单里。 */
    @Test
    void trashedFilesAndDirectoriesAreExcluded() throws Exception {
        Ctx ctx = createDevice();
        UUID rootId = rootOf(ctx);
        User admin = admin();
        var me = principal(admin);
        var gone = upload(admin, rootId, "gone.txt", "g".getBytes(StandardCharsets.UTF_8));
        upload(admin, rootId, "keep.txt", "k".getBytes(StandardCharsets.UTF_8));
        UUID dir = files.createDir(me, rootId, "dir").id();
        upload(admin, dir, "child.txt", "c".getBytes(StandardCharsets.UTF_8));

        files.trash(me, gone.nodeId());
        files.trash(me, dir);

        List<String> paths = JsonPath.read(manifest(ctx.token(), ctx.deviceId(), null, 50),
            "$.items[*].relPath");
        assertThat(paths).containsExactly("keep.txt");
    }

    /** 零字节文件:0 块版本,首/末块哈希均为 null。 */
    @Test
    void zeroByteFileHasSizeZeroAndNoChunkHashes() throws Exception {
        Ctx ctx = createDevice();
        UUID rootId = rootOf(ctx);
        User admin = admin();
        UUID uploadId = uploads.start(admin, rootId, "empty-" + UUID.randomUUID(), 0, MTIME);
        uploads.complete(admin.getId(), uploadId);

        String body = manifest(ctx.token(), ctx.deviceId(), null, 50);
        assertThat(JsonPath.<List<?>>read(body, "$.items")).hasSize(1);
        assertThat(JsonPath.<Integer>read(body, "$.items[0].size")).isZero();
        assertThat(JsonPath.<String>read(body, "$.items[0].firstChunkSha")).isNull();
        assertThat(JsonPath.<String>read(body, "$.items[0].lastChunkSha")).isNull();
    }

    /** 备份根路径:`home/自动备份/<deviceId>`,且重复调用返回同一 rootNodeId。 */
    @Test
    void rootDirectoryIsDeviceDirUnderAutoBackupAndIsIdempotent() throws Exception {
        Ctx ctx = createDevice();
        String first = manifest(ctx.token(), ctx.deviceId(), null, 50);
        UUID rootId = UUID.fromString(JsonPath.<String>read(first, "$.rootNodeId"));

        Map<String, Object> root = jdbc.queryForMap(
            "select kind, name, parent_id from nodes where id = ?", rootId);
        assertThat(root.get("kind")).isEqualTo("DIR");
        assertThat(root.get("name")).isEqualTo(ctx.deviceId());
        UUID backupId = (UUID) root.get("parent_id");
        Map<String, Object> backup = jdbc.queryForMap(
            "select kind, name, parent_id from nodes where id = ?", backupId);
        assertThat(backup.get("kind")).isEqualTo("DIR");
        assertThat(backup.get("name")).isEqualTo("自动备份");
        User admin = admin();
        assertThat(backup.get("parent_id")).isEqualTo(files.homeOf(principal(admin)).getId());

        String second = manifest(ctx.token(), ctx.deviceId(), null, 50);
        assertThat(JsonPath.<String>read(second, "$.rootNodeId")).isEqualTo(rootId.toString());
    }

    /** 备份目录路径被同名 FILE 占用 → 409(不能把文件当目录根)。 */
    @Test
    void fileOccupyingAutoBackupPathIsConflict() throws Exception {
        String username = "man-f-" + UUID.randomUUID().toString().substring(0, 8);
        Auth admin = login("admin", "admin-secret");
        mvc.perform(post("/api/v1/users").contentType(MediaType.APPLICATION_JSON)
                .header("Cookie", admin.cookie()).header("X-CSRF", admin.csrf())
                .content("{\"username\":\"" + username + "\",\"displayName\":\"F\",\"password\":\"secret123\"}"))
            .andExpect(status().isOk());
        Ctx ctx = createDevice(username, "secret123");
        User member = users.findByUsername(username).orElseThrow();
        UUID homeId = files.ensureUserHome(member).getId();
        upload(member, homeId, "自动备份", "x".getBytes(StandardCharsets.UTF_8));

        String body = mvc.perform(get("/api/v1/backup/manifest")
                .param("deviceId", ctx.deviceId())
                .header("Authorization", "Bearer " + ctx.token()))
            .andExpect(status().isConflict())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<String>read(body, "$.message"))
            .contains("备份目录路径被同名文件占用")
            .contains("自动备份");
    }

    /** 首/末块哈希必须来自 seq 最小/最大的块,而不是同一块。 */
    @Test
    void firstAndLastChunkShasFollowChunkOrder() throws Exception {
        Ctx ctx = createDevice();
        UUID rootId = rootOf(ctx);
        User admin = admin();
        int chunk = 4 * 1024 * 1024;
        byte[] c0 = new byte[chunk];
        byte[] c1 = new byte[chunk];
        Arrays.fill(c0, (byte) 'A');
        Arrays.fill(c1, (byte) 'B');
        String sha0 = Sha256.hex(c0);
        String sha1 = Sha256.hex(c1);
        assertThat(sha0).isNotEqualTo(sha1);

        UUID uploadId = uploads.start(admin, rootId, "chunked.bin", (long) chunk * 2, MTIME);
        uploads.acceptChunk(admin.getId(), uploadId, 0, new ByteArrayInputStream(c0), sha0);
        uploads.acceptChunk(admin.getId(), uploadId, 1, new ByteArrayInputStream(c1), sha1);
        uploads.complete(admin.getId(), uploadId);

        String body = manifest(ctx.token(), ctx.deviceId(), null, 50);
        assertThat(JsonPath.<String>read(body, "$.items[0].relPath")).isEqualTo("chunked.bin");
        assertThat(JsonPath.<String>read(body, "$.items[0].firstChunkSha")).isEqualTo(sha0);
        assertThat(JsonPath.<String>read(body, "$.items[0].lastChunkSha")).isEqualTo(sha1);
    }

    /** manifestSha256 = SHA-256(各块 hex 按 seq 拼接后的 UTF-8 字节),与 UploadService 一致。 */
    @Test
    void manifestSha256MirrorsConcatenatedChunkHashes() throws Exception {
        Ctx ctx = createDevice();
        UUID rootId = rootOf(ctx);
        User admin = admin();
        int chunk = 4 * 1024 * 1024;
        byte[] c0 = new byte[chunk];
        byte[] c1 = new byte[chunk];
        Arrays.fill(c0, (byte) 'A');
        Arrays.fill(c1, (byte) 'B');
        String sha0 = Sha256.hex(c0);
        String sha1 = Sha256.hex(c1);

        UUID uploadId = uploads.start(admin, rootId, "manifest.bin", (long) chunk * 2, MTIME);
        uploads.acceptChunk(admin.getId(), uploadId, 0, new ByteArrayInputStream(c0), sha0);
        uploads.acceptChunk(admin.getId(), uploadId, 1, new ByteArrayInputStream(c1), sha1);
        uploads.complete(admin.getId(), uploadId);

        String body = manifest(ctx.token(), ctx.deviceId(), null, 50);
        assertThat(JsonPath.<String>read(body, "$.items[0].manifestSha256"))
            .isEqualTo(Sha256.hex((sha0 + sha1).getBytes(StandardCharsets.UTF_8)));
    }

    /** limit 夹取:0 → 1 条;500 → 200 上限(少量数据时只断言数组正常返回)。 */
    @Test
    void limitIsClampedToOneAndTwoHundred() throws Exception {
        Ctx ctx = createDevice();
        UUID rootId = rootOf(ctx);
        User admin = admin();
        upload(admin, rootId, "p.txt", "p".getBytes(StandardCharsets.UTF_8));
        upload(admin, rootId, "q.txt", "q".getBytes(StandardCharsets.UTF_8));

        String zero = manifest(ctx.token(), ctx.deviceId(), null, 0);
        assertThat(JsonPath.<List<?>>read(zero, "$.items")).hasSize(1);

        String large = manifest(ctx.token(), ctx.deviceId(), null, 500);
        List<String> largePaths = JsonPath.read(large, "$.items[*].relPath");
        assertThat(largePaths).containsExactly("p.txt", "q.txt");
    }
}
