package com.pnas.server.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.common.error.BusinessException;
import java.nio.file.Files;
import com.pnas.server.files.domain.FileVersion;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc
class VersionApiIntegrationTest extends AbstractIntegrationTest {
    private static final int BLOCK = 4 * 1024 * 1024;
    private static final String NODE = "/api/v1/nodes/{id}";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserService users;
    @Autowired UserRepository userRepo;
    @Autowired FilesService files;
    @Autowired UploadService uploads;
    @Autowired FileVersionRepository versions;
    @Autowired VersionWriter writer;
    @Autowired BlobStore blobs;
    @Autowired TreeTransferService transfers;
    @Autowired AclService acl;
    @Autowired JdbcTemplate jdbc;

    private record Actor(User user, SessionPrincipal me, String cookie, String csrf) {}
    private Actor owner;
    private UUID parent;

    private Actor login(User user, String password) throws Exception {
        var response = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", user.getUsername(), "password", password))))
            .andExpect(status().isOk()).andReturn().getResponse();
        return new Actor(user, new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), UUID.randomUUID()),
            response.getHeader("Set-Cookie").split(";")[0], response.getHeader("X-CSRF-Token"));
    }

    private Actor member() throws Exception {
        return login(users.createMember("version-" + UUID.randomUUID(), "成员", "secret123"), "secret123");
    }

    @BeforeEach
    void setup() throws Exception {
        owner = member();
        parent = files.createDir(owner.me(), null, "目录").id();
    }

    private UUID prepare(String name, byte[] data, Instant mtime) {
        UUID upload = uploads.start(owner.user(), parent, name, data.length, mtime);
        for (int i = 0; i < data.length; i += BLOCK) {
            byte[] part = Arrays.copyOfRange(data, i, Math.min(i + BLOCK, data.length));
            uploads.acceptChunk(owner.me().userId(), upload, i / BLOCK, new ByteArrayInputStream(part), Sha256.hex(part));
        }
        return upload;
    }

    @Test
    void missingReceivedBlockCannotPublish() throws Exception {
        byte[] bytes = UUID.randomUUID().toString().getBytes();
        var session = prepare("待发布", bytes, null);
        var path = blobs.blobPath(Sha256.hex(bytes));
        Files.delete(path);
        try {
            assertThatThrownBy(() -> uploads.complete(owner.me().userId(), session))
                .isInstanceOf(BusinessException.class);
            assertThat(jdbc.queryForObject("select state from upload_sessions where id=?", String.class, session))
                .isEqualTo("OPEN");
        } finally {
            Files.write(path, bytes);
        }
        assertThat(uploads.complete(owner.me().userId(), session).versionNo()).isOne();
    }

    @Test
    void shortBlockRejectsCopyAndRollbackAtomically() throws Exception {
        byte[] bytes = UUID.randomUUID().toString().getBytes();
        UUID file = upload("待复制", bytes);
        var path = blobs.blobPath(Sha256.hex(bytes));
        Files.write(path, new byte[]{1});
        try {
            assertThatThrownBy(() -> transfers.copy(owner.me(), file, parent, "副本"))
                .isInstanceOf(BusinessException.class);
            assertThat(jdbc.queryForObject("select count(*) from nodes where parent_id=? and name='副本'",
                Integer.class, parent)).isZero();
            upload("待复制", (byte) 2);
            rollback(owner, file, 1, 2).andExpect(status().isBadRequest());
            assertThat(versions.findByNodeIdAndVersionNo(file, 3)).isEmpty();
        } finally {
            Files.write(path, bytes);
        }
    }

    private UUID upload(String name, byte... data) {
        return uploads.complete(owner.me().userId(), prepare(name, data, null)).nodeId();
    }

    private FileVersion version(UUID file, int no) {
        return versions.findByNodeIdAndVersionNo(file, no).orElseThrow();
    }

    private ResultActions rollback(Actor actor, UUID file, int no, int expected) throws Exception {
        return mvc.perform(post(NODE + "/versions/{no}/rollback", file, no)
            .header("Cookie", actor.cookie()).header("X-CSRF", actor.csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"expectedCurrentVersionNo\":" + expected + "}"));
    }

    private MockHttpServletResponse download(Actor actor, UUID file, Integer no, String range) throws Exception {
        String path = no == null ? "/content" : "/versions/" + no + "/content";
        var request = get(NODE + path, file).header("Cookie", actor.cookie());
        if (range != null) request.header("Range", range);
        var result = mvc.perform(request).andExpect(status().is(range == null ? 200 : 206))
            .andExpect(request().asyncStarted()).andReturn();
        assertThat(result.getAsyncResult(10000)).isNull();
        return result.getResponse();
    }

    @Test
    void rollbackAppendsAndPinsRange() throws Exception {
        byte[] original = new byte[BLOCK + 2];
        original[BLOCK - 1] = 41;
        original[BLOCK] = 42;
        var session = prepare("文件", original, Instant.parse("2020-01-01T00:00:00Z"));
        UUID file = uploads.complete(owner.me().userId(), session).nodeId();
        jdbc.update("update file_versions set mime_type='image/png' where node_id=?", file);
        upload("文件", (byte) 7);
        var admin = login(userRepo.findByUsername("admin").orElseThrow(), "admin-secret");
        var result = rollback(admin, file, 1, 2).andExpect(status().isOk()).andExpect(jsonPath("$.createdAt").isNotEmpty())
            .andReturn().getResponse();
        var dto = json.readValue(result.getContentAsByteArray(), FilesService.VersionDto.class);
        var list = files.listVersions(owner.me(), file);
        var numbers = list.stream().map(FilesService.VersionDto::versionNo).toList();
        assertThat(numbers).containsExactly(3, 2, 1);
        assertThat(dto).isEqualTo(list.getFirst());
        var v3 = version(file, 3);
        assertThat(dto.createdAt()).isEqualTo(v3.getCreatedAt()).isAfter(version(file, 2).getCreatedAt());
        assertThat(v3.getCreatedBy().getId()).isEqualTo(admin.me().userId());
        assertThat(writer.from(v3)).isEqualTo(writer.from(version(file, 1)));
        assertThat(files.sizeOf(owner.me(), file)).isEqualTo(original.length);
        assertThat(jdbc.queryForList("select actor_id from audit_events where action='VERSION_ROLLBACK' and resource_id=?",
            UUID.class, file.toString())).containsExactly(admin.me().userId());
        assertThat(jdbc.queryForList("select payload->>'versionId' from jobs where type='media.scan' and payload->>'versionId'=?",
            String.class, v3.getId().toString())).containsExactly(v3.getId().toString());

        var sha1 = Sha256.hex(download(owner, file, 1, null).getContentAsByteArray());
        var sha3 = Sha256.hex(download(admin, file, 3, null).getContentAsByteArray());
        assertThat(sha1).isEqualTo(Sha256.hex(original));
        assertThat(sha3).isEqualTo(sha1);
        assertThat(download(owner, file, 2, null).getContentAsByteArray()).containsExactly(7);
        var range = download(owner, file, 1, "bytes=4194303-4194304");
        assertThat(range.getHeader("Content-Range")).isEqualTo("bytes 4194303-4194304/4194306");
        assertThat(range.getHeader("Content-Length")).isEqualTo("2");
        assertThat(range.getContentAsByteArray()).containsExactly(41, 42);
    }

    @Test
    void legacyReadersStillSupportCurrentSlicesAndFullHistoricalStreams() throws Exception {
        UUID file = upload("文件", (byte) 1);
        var first = version(file, 1);
        upload("文件", (byte) 2, (byte) 3, (byte) 4);
        var slice = files.content(owner.me(), file, 1, 10);
        assertThat(slice.totalSize()).isEqualTo(3);
        assertThat(slice.start()).isOne();
        assertThat(slice.length()).isEqualTo(2);
        try (var current = slice.stream(); var historical = files.openVersion(first.getId())) {
            assertThat(current.readAllBytes()).containsExactly(3, 4);
            assertThat(historical.readAllBytes()).containsExactly(1);
        }
    }

    @Test
    void sharedWriterCanOnlyDownloadCurrentAndTrashBlocksEvenOwner() throws Exception {
        UUID file = upload("文件", (byte) 1);
        upload("文件", (byte) 2);
        var member = member();
        acl.setAcl(owner.me(), parent, List.of(new AclService.EntryDto("USER", member.me().userId(), "rwd", true)));
        assertThat(download(member, file, null, null).getContentAsByteArray()).containsExactly(2);
        assertNoHistory(member, file);
        files.trash(owner.me(), parent);
        assertNoHistory(owner, file);
        mvc.perform(get(NODE + "/content", file).header("Cookie", owner.cookie())).andExpect(status().isForbidden());
    }

    private void assertNoHistory(Actor actor, UUID file) throws Exception {
        for (String path : List.of("/versions", "/versions/1/content", "/versions/2/content")) {
            mvc.perform(get(NODE + path, file).header("Cookie", actor.cookie())).andExpect(status().isForbidden());
        }
        rollback(actor, file, 1, 2).andExpect(status().isForbidden());
    }

    @Test
    void emptyHistoryIsBoundToNodeAndStaleRequestsHaveNoEffects() throws Exception {
        UUID file = upload("空");
        upload("另一文件", (byte) 1);
        upload("另一文件", (byte) 2);
        var empty = download(owner, file, 1, null);
        assertThat(empty.getHeader("Content-Length")).isEqualTo("0");
        assertThat(empty.getContentAsByteArray()).isEmpty();
        mvc.perform(get(NODE + "/versions/1/content", file).header("Cookie", owner.cookie()).header("Range", "bytes=0-"))
            .andExpect(status().isRequestedRangeNotSatisfiable());
        mvc.perform(get(NODE + "/versions/2/content", file).header("Cookie", owner.cookie())).andExpect(status().isNotFound());
        rollback(owner, file, 2, 1).andExpect(status().isNotFound());
        rollback(owner, file, 1, 1).andExpect(status().isConflict());
        rollback(owner, file, 1, 0).andExpect(status().isBadRequest());
        mvc.perform(post(NODE + "/versions/1/rollback", file).header("Cookie", owner.cookie())
            .contentType(MediaType.APPLICATION_JSON).content("{\"expectedCurrentVersionNo\":1}"))
            .andExpect(status().isForbidden());
        upload("空", (byte) 8);
        rollback(owner, file, 1, 1).andExpect(status().isConflict());
        assertThat(files.listVersions(owner.me(), file)).hasSize(2);
        assertThat(rollbackCount(file)).isZero();
        assertThat(scanCount(file)).isEqualTo(2);
    }

    private int rollbackCount(UUID file) {
        return jdbc.queryForObject("select count(*) from audit_events where resource_id=? and action='VERSION_ROLLBACK'",
            Integer.class, file.toString());
    }

    private int scanCount(UUID file) {
        return jdbc.queryForObject("select count(*) from jobs where type='media.scan' and payload->>'nodeId'=?",
            Integer.class, file.toString());
    }

    @Test
    void twoRollbacksOnlyAppendOnce() throws Exception {
        UUID file = upload("文件", (byte) 1);
        upload("文件", (byte) 2);
        var start = new CyclicBarrier(2);
        Callable<Integer> attempt = () -> {
            start.await(10, TimeUnit.SECONDS);
            return rollback(owner, file, 1, 2).andReturn().getResponse().getStatus();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(attempt);
            var b = pool.submit(attempt);
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
        }
        assertThat(files.listVersions(owner.me(), file)).extracting(FilesService.VersionDto::versionNo).containsExactly(3, 2, 1);
        assertThat(rollbackCount(file)).isOne();
        assertThat(scanCount(file)).isEqualTo(3);
    }

    @Test
    void concurrentUploadAndRollbackPublishInOrder() throws Exception {
        UUID file = upload("文件", (byte) 1);
        upload("文件", (byte) 2);
        UUID pending = prepare("文件", new byte[]{3, 4}, null);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var publishing = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return uploads.complete(owner.me().userId(), pending);
            });
            start.await(10, TimeUnit.SECONDS);
            int status = rollback(owner, file, 1, 2).andReturn().getResponse().getStatus();
            int latest = publishing.get(15, TimeUnit.SECONDS).versionNo();
            assertThat(status).isIn(200, 409);
            assertThat(latest).isEqualTo(status == 200 ? 4 : 3);
            assertThat(rollbackCount(file)).isEqualTo(latest - 3);
            assertThat(scanCount(file)).isEqualTo(latest);
            assertThat(download(owner, file, null, null).getContentAsByteArray()).containsExactly(3, 4);
        }
    }
}
