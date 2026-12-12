package com.pnas.server.files;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UploadServiceTest extends AbstractIntegrationTest {

    @Autowired UploadService uploads;
    @Autowired FilesService files;
    @Autowired UserRepository users;
    @Autowired BlobStore blobs;
    @Autowired JdbcTemplate jdbc;
    @Autowired AclService acl;
    @Autowired FileVersionRepository versions;
    @Autowired TransactionTemplate tx;
    @Autowired MutationLock lock;
    @Autowired NodeRepository nodes;
    @Autowired VersionWriter writer;
    @Autowired FileEvents events;

    private User admin() {
        return users.findByUsername("admin").orElseThrow();
    }

    /** 走完整上传流程(单块即可,内容 < 4MiB)。 */
    private UploadService.Completed upload(User owner, UUID parentId, String name, byte[] content) {
        UUID uploadId = uploads.start(owner, parentId, name, content.length);
        uploads.acceptChunk(owner.getId(), uploadId, 0, new ByteArrayInputStream(content), Sha256.hex(content));
        return uploads.complete(owner.getId(), uploadId);
    }

    @Test
    void uploadTwoChunksCreatesVersionedFile() {
        var admin = admin();
        var home = files.ensureUserHome(admin);
        // 服务端分块固定 4MiB(全局约束);两个整块 = 8MiB
        int chunk = 4 * 1024 * 1024;
        byte[] a = new byte[chunk];
        byte[] b = new byte[chunk];
        java.util.Arrays.fill(a, (byte) 'A');
        java.util.Arrays.fill(b, (byte) 'B');

        var up = uploads.start(admin, home.getId(), "report.txt", a.length + b.length);
        String shaA = Sha256.hex(a);
        String shaB = Sha256.hex(b);
        uploads.acceptChunk(admin.getId(), up, 1, new ByteArrayInputStream(b), shaB);
        uploads.acceptChunk(admin.getId(), up, 0, new ByteArrayInputStream(a), shaA);
        var done = uploads.complete(admin.getId(), up);

        assertThat(done.nodeId()).isNotNull();
        assertThat(done.versionNo()).isEqualTo(1);
        assertThat(blobs.exists(shaA)).isTrue();
        assertThat(blobs.exists(shaB)).isTrue();
        var version = versions.findByNodeIdAndVersionNo(done.nodeId(), 1).orElseThrow();
        assertThat(writer.from(version)).isEqualTo(new VersionWriter.Data(2L * chunk, "application/octet-stream",
            Sha256.hex((shaA + shaB).getBytes(StandardCharsets.UTF_8)), null, List.of(
                new VersionWriter.Part(0, shaA, chunk), new VersionWriter.Part(1, shaB, chunk))));
    }

    @Test
    void appendReusesVersionDataAndEventsWaitForCommit() {
        var owner = admin();
        var home = files.ensureUserHome(owner);
        var library = UUID.randomUUID();
        var modified = Instant.parse("2024-05-01T00:00:00Z");
        UUID id = uploads.start(owner, home.getId(), "源-" + library, 1, modified);
        byte[] content = {7};
        uploads.acceptChunk(owner.getId(), id, 0, new ByteArrayInputStream(content), Sha256.hex(content));
        var source = uploads.complete(owner.getId(), id);
        var data = writer.from(versions.findByNodeIdAndVersionNo(source.nodeId(), 1).orElseThrow());
        assertThat(data.sourceMtime()).isEqualTo(modified);
        var copy = tx.execute(status -> {
            lock.acquire();
            var parent = nodes.findByIdForUpdate(home.getId()).orElseThrow();
            var file = nodes.save(Node.file(owner, parent, "副本-" + library));
            var version = writer.append(file, owner, data);
            events.afterCommit(Set.of(version.getId()), Set.of(library));
            assertThat(scanCount(file.getId())).isZero();
            assertThat(libraryScanCount(library)).isZero();
            return file.getId();
        });
        assertThat(writer.from(versions.findByNodeIdAndVersionNo(copy, 1).orElseThrow())).isEqualTo(data);
        assertThat(nodes.findById(copy).orElseThrow().getSizeBytes()).isOne();
        assertThat(scanCount(copy)).isOne();
        assertThat(libraryScanCount(library)).isOne();
    }

    @Test
    void rejectsGapsWrongTotalAndWrongManifestBeforeAppend() {
        var owner = admin();
        var source = upload(owner, files.ensureUserHome(owner).getId(), UUID.randomUUID().toString(), new byte[]{7});
        var data = writer.from(versions.findByNodeIdAndVersionNo(source.nodeId(), 1).orElseThrow());
        for (var bad : List.of(
            new VersionWriter.Data(1, null, data.manifestSha256(), null,
                List.of(new VersionWriter.Part(1, data.parts().getFirst().blobHash(), 1))),
            new VersionWriter.Data(2, null, data.manifestSha256(), null, data.parts()),
            new VersionWriter.Data(1, null, "0".repeat(64), null, data.parts()))) {
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                lock.acquire();
                writer.append(nodes.findByIdForUpdate(source.nodeId()).orElseThrow(), owner, bad);
            })).isInstanceOf(BusinessException.class);
        }
        assertThat(versions.findByNodeIdAndVersionNo(source.nodeId(), 2)).isEmpty();
    }

    private int libraryScanCount(UUID library) {
        return jdbc.queryForObject("select count(*) from jobs where type='library.scan' and payload->>'libraryId'=?",
            Integer.class, library.toString());
    }

    @Test
    void zeroByteFileCreatesVersionWithoutChunks() {
        var admin = admin();
        var home = files.ensureUserHome(admin);
        UUID uploadId = uploads.start(admin, home.getId(), "empty-" + UUID.randomUUID() + ".txt", 0);

        assertThatThrownBy(() -> uploads.acceptChunk(admin.getId(), uploadId, 0,
            new ByteArrayInputStream(new byte[0]), Sha256.hex(new byte[0])))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("空文件");

        var done = uploads.complete(admin.getId(), uploadId);
        assertThat(done.versionNo()).isEqualTo(1);
        assertThat(done.size()).isZero();
    }

    @Test
    void reuploadSameNameCreatesNewVersionAndDetectsDuplicateContent() {
        var admin = admin();
        var home = files.ensureUserHome(admin);
        String name = "versioned-" + UUID.randomUUID() + ".txt";
        byte[] first = "v1-content".getBytes(StandardCharsets.UTF_8);
        byte[] second = "v2-content".getBytes(StandardCharsets.UTF_8);

        var v1 = upload(admin, home.getId(), name, first);
        assertThat(v1.versionNo()).isEqualTo(1);
        assertThat(v1.dedup()).isFalse();

        // FR-FS-04:同名再传 = 新版本,绝不覆盖
        var v2 = upload(admin, home.getId(), name, second);
        assertThat(v2.nodeId()).isEqualTo(v1.nodeId());
        assertThat(v2.versionNo()).isEqualTo(2);
        assertThat(v2.dedup()).isFalse();

        // 相同内容再次上传 → 去重命中(清单哈希已存在)
        var v3 = upload(admin, home.getId(), name, second);
        assertThat(v3.versionNo()).isEqualTo(3);
        assertThat(v3.dedup()).isTrue();
    }

    @Test
    void sameNameDirectoryBlocksFileWrite() {
        var admin = admin();
        var home = files.ensureUserHome(admin);
        String name = "clash-" + UUID.randomUUID();
        files.createDir(new com.pnas.server.auth.SessionPrincipal(
            admin.getId(), admin.getUsername(), admin.getRole(), UUID.randomUUID()), home.getId(), name);

        byte[] content = "payload".getBytes(StandardCharsets.UTF_8);
        UUID uploadId = uploads.start(admin, home.getId(), name, content.length);
        uploads.acceptChunk(admin.getId(), uploadId, 0, new ByteArrayInputStream(content),
            Sha256.hex(content));

        // 同名目录存在时,complete 必须拒绝(P2 评审 Critical#1:否则会给目录挂上文件版本)
        assertThatThrownBy(() -> uploads.complete(admin.getId(), uploadId))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("同名目录");
    }

    @Test
    void completeIsIdempotentOnAlreadyCompletedSession() {
        var admin = admin();
        var home = files.ensureUserHome(admin);
        byte[] content = ("idem-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String name = "idem-" + UUID.randomUUID() + ".txt";

        UUID uploadId = uploads.start(admin, home.getId(), name, content.length);
        uploads.acceptChunk(admin.getId(), uploadId, 0, new ByteArrayInputStream(content),
            Sha256.hex(content));
        var first = uploads.complete(admin.getId(), uploadId);
        // 崩溃后重试/探测:不得新建版本,返回既有结果
        var second = uploads.complete(admin.getId(), uploadId);

        assertThat(first.dedup()).isFalse();
        assertThat(second).isEqualTo(first);
        assertThat(scanCount(first.nodeId())).isOne();
    }

    private SessionPrincipal principal(User user) {
        return new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), UUID.randomUUID());
    }

    private int scanCount(UUID nodeId) {
        return jdbc.queryForObject("select count(*) from jobs where type='media.scan' and payload->>'nodeId'=?",
            Integer.class, nodeId.toString());
    }

    @Test
    void retryDoesNotFollowReusedName() {
        var owner = admin();
        var me = principal(owner);
        var parent = files.createDir(me, null, "重试-" + UUID.randomUUID()).id();
        var session = uploads.start(owner, parent, "原名", 0);
        var original = uploads.complete(owner.getId(), session);
        var originalId = original.nodeId();
        upload(owner, parent, "原名", new byte[]{1});
        assertThat(uploads.complete(owner.getId(), session)).isEqualTo(original);
        files.rename(me, originalId, "新名");
        var replacement = upload(owner, parent, "原名", new byte[]{2});

        var retry = uploads.complete(owner.getId(), session);
        assertThat(retry.nodeId()).isEqualTo(originalId);
        assertThat(retry.versionNo()).isEqualTo(1);
        assertThat(retry).isEqualTo(original);
        assertThat(versions.findAllByNodeIdOrderByVersionNoDesc(originalId)).hasSize(2);
        assertThat(scanCount(originalId)).isEqualTo(2);
        assertThat(scanCount(replacement.nodeId())).isOne();
    }

    @Test
    void retryIgnoresDirectoryAtOldNameButRechecksOriginalPermissions() {
        var owner = principal(admin());
        var writer = users.save(User.create("writer-" + UUID.randomUUID(), "乙", "unused", User.Role.MEMBER));
        var parent = files.createDir(owner, null, "共享-" + UUID.randomUUID()).id();
        acl.setAcl(owner, parent, List.of(new AclService.EntryDto("USER", writer.getId(), "rw", true)));
        var session = uploads.start(writer, parent, "旧名", 0);
        var first = uploads.complete(writer.getId(), session);
        files.rename(owner, first.nodeId(), "新名");
        files.createDir(owner, parent, "旧名");
        assertThat(uploads.complete(writer.getId(), session)).isEqualTo(first);

        acl.setAcl(owner, first.nodeId(), List.of(new AclService.EntryDto("USER", writer.getId(), "r", true)));
        assertThatThrownBy(() -> uploads.complete(writer.getId(), session))
            .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(scanCount(first.nodeId())).isOne();
    }

    @Test
    void retryRejectsTrashedOrMismatchedResult() {
        var owner = admin();
        var parent = files.createDir(principal(owner), null, "回收-" + UUID.randomUUID()).id();
        var session = uploads.start(owner, parent, "文件", 0);
        var first = uploads.complete(owner.getId(), session);
        files.trash(principal(owner), first.nodeId());
        var other = upload(owner, parent, "文件", new byte[]{3});
        assertThatThrownBy(() -> uploads.complete(owner.getId(), session))
            .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));
        jdbc.update("update upload_sessions set completed_node_id=? where id=?", other.nodeId(), session);
        assertThatThrownBy(() -> uploads.complete(owner.getId(), session))
            .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(scanCount(other.nodeId())).isOne();
    }

    @Test
    void concurrentCompletionsSerializeByDestinationAndSession() throws Exception {
        var owner = admin();
        var parent = files.ensureUserHome(owner).getId();
        String name = "并发-" + UUID.randomUUID();
        var one = uploads.start(owner, parent, name, 0);
        var two = uploads.start(owner, parent, name, 0);
        var results = race(owner.getId(), one, two);
        assertThat(results).extracting(UploadService.Completed::versionNo).containsExactlyInAnyOrder(1, 2);
        assertThat(results).extracting(UploadService.Completed::nodeId).containsOnly(results.getFirst().nodeId());
        var three = uploads.start(owner, parent, name, 0);
        var same = race(owner.getId(), three, three);
        assertThat(same.getFirst().versionNo()).isEqualTo(3);
        assertThat(same.getLast()).isEqualTo(same.getFirst());
        assertThat(versions.findAllByNodeIdOrderByVersionNoDesc(results.getFirst().nodeId())).hasSize(3);
        assertThat(scanCount(results.getFirst().nodeId())).isEqualTo(3);
    }

    private List<UploadService.Completed> race(UUID actor, UUID one, UUID two) throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var calls = List.of(one, two).stream().map(id -> pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return uploads.complete(actor, id);
            })).toList();
            return List.of(calls.getFirst().get(20, TimeUnit.SECONDS), calls.getLast().get(20, TimeUnit.SECONDS));
        }
    }

    @Test
    void onlySuccessfulChunksRefreshActivityIncludingDuplicates() {
        var owner = admin();
        var session = uploads.start(owner, files.ensureUserHome(owner).getId(), "活动-" + UUID.randomUUID(), 1);
        byte[] content = {1};
        for (int attempt = 0; attempt < 2; attempt++) {
            jdbc.update("update upload_sessions set last_activity_at=? where id=?", Timestamp.from(Instant.EPOCH), session);
            assertThatThrownBy(() -> uploads.acceptChunk(owner.getId(), session, 0,
                new ByteArrayInputStream(content), Sha256.hex(session.toString().getBytes(StandardCharsets.UTF_8)))).isInstanceOf(BusinessException.class);
            String activity = "select last_activity_at from upload_sessions where id=?";
            assertThat(jdbc.queryForObject(activity, Timestamp.class, session).toInstant()).isEqualTo(Instant.EPOCH);
            // 活动时间来自应用而非数据库的 created_at；只允许 PostgreSQL 微秒精度的舍入差异。
            Instant before = Instant.now();
            uploads.acceptChunk(owner.getId(), session, 0, new ByteArrayInputStream(content), Sha256.hex(content));
            assertThat(jdbc.queryForObject(activity, Timestamp.class, session).toInstant())
                .isBetween(before.minusNanos(1_000), Instant.now().plusNanos(1_000));
        }
    }

    @Test
    void rollbackPublishesNeitherResultNorScan() {
        var owner = admin();
        var session = uploads.start(owner, files.ensureUserHome(owner).getId(), "回滚-" + UUID.randomUUID(), 0);
        var node = tx.execute(status -> {
            var result = uploads.complete(owner.getId(), session);
            assertThat(scanCount(result.nodeId())).isZero();
            status.setRollbackOnly();
            return result.nodeId();
        });
        assertThat(scanCount(node)).isZero();
        assertThat(uploads.complete(owner.getId(), session).versionNo()).isOne();
    }

    @Test
    void startValidatesNameBeforeUsingItInLockQuery() {
        var owner = admin();
        var home = files.ensureUserHome(owner);
        assertThatThrownBy(() -> uploads.start(owner, home.getId(), "a\0b", 0))
            .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void emptyUploadCanStartAndFinishInSameTransaction() {
        var owner = admin();
        var home = files.ensureUserHome(owner);
        var done = tx.execute(status -> {
            var id = uploads.start(owner, home.getId(), "空-" + UUID.randomUUID(), 0);
            return uploads.complete(owner.getId(), id);
        });
        assertThat(scanCount(done.nodeId())).isOne();
    }

    @Test
    void negativeSizeIsRejected() {
        var admin = admin();
        var home = files.ensureUserHome(admin);
        assertThatThrownBy(() -> uploads.start(admin, home.getId(), "bad.txt", -1))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("不能为负");
    }
}
