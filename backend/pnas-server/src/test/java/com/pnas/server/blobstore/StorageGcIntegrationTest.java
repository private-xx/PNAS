package com.pnas.server.blobstore;

import com.pnas.server.GcTestSupport;
import com.pnas.server.audit.AuditService;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.backup.scrub.ScrubService;
import com.pnas.server.common.MutationLock;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.UploadService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.job.JobService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.time.temporal.ChronoUnit.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {"spring.flyway.default-schema=gc_tests", "spring.datasource.hikari.schema=gc_tests"})
class StorageGcIntegrationTest extends GcTestSupport {
    @Override protected String schema() { return "gc_tests"; }
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired MutationLock tree;
    @SpyBean AuditService audit;
    @SpyBean MaintenanceLock maintenance;
    @SpyBean GcCandidates evidence;
    @SpyBean GcInventory inventory;
    @Autowired BlobStore blobs;
    @Autowired DerivedStore derived;
    @Autowired JobService jobs;
    @Autowired UploadService uploads;
    @Autowired UserRepository users;
    @Autowired UserService members;
    @Autowired FilesService files;
    @Autowired ScrubService scrub;
    SessionPrincipal me;
    UUID home;
    byte[] data = UUID.randomUUID().toString().getBytes();
    String hash = Sha256.hex(data);

    @BeforeEach
    void setup() {
        jdbc.update("delete from jobs");
        jdbc.update("delete from gc_candidates");
        enableGc();
        var user = users.findByUsername("admin").orElseThrow();
        me = new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), UUID.randomUUID());
        home = files.createDir(me, null, UUID.randomUUID().toString()).id();
    }

    private Path orphan() throws Exception {
        blobs.store(new ByteArrayInputStream(data), data.length, hash);
        return blobs.blobPath(hash);
    }

    private UUID receive(UUID user, UUID parent, byte[] bytes) {
        UUID id = uploads.start(user, parent, "文件", bytes.length, null);
        uploads.acceptChunk(user, id, 0, new ByteArrayInputStream(bytes), Sha256.hex(bytes));
        return id;
    }

    private boolean candidate(String sha) {
        return jdbc.queryForObject("select exists(select 1 from gc_candidates where sha=?)", Boolean.class, sha);
    }

    @Test
    void collectsOnlyAfterSecondUnreferencedScan() throws Exception {
        Path file = orphan();
        assertThat(gc(true)).containsEntry("deleted", 0);
        assertThat(candidate(hash)).isTrue();
        when(clock.instant()).thenReturn(START.plus(24, HOURS).minus(1, MICROS));
        var waiting = gc(false);
        assertThat(waiting).containsEntry("deleted", 0);
        assertThat(waiting.get("skipReasons").toString()).contains("GRACE");
        assertThat(file).hasBinaryContent(data);
        when(clock.instant()).thenReturn(START.plus(24, HOURS));
        try (var reader = maintenance.shared()) {
            assertThat(gc(false)).containsEntry("deleted", 0);
        }
        assertThat(gc(true)).containsEntry("deleted", 0);
        assertThat(file).exists();
        var result = gc(false);
        assertThat((int) result.get("deleted")).isPositive();
        assertThat((int) result.get("deletedBytes")).isGreaterThanOrEqualTo(data.length);
        assertThat(file).doesNotExist();
        assertThat(candidate(hash)).isFalse();
        assertThat(gc(false)).containsEntry("deletedBytes", 0);
    }

    @Test
    void referencesPublishedAndReleasedBetweenScansRestartBothClocks() throws Exception {
        Path file = orphan();
        String manifest = Sha256.hex(hash.getBytes());
        derived.writeAtomic(manifest, 256, data);
        Path hls = GcInventoryTest.hls(derived, manifest);
        gc(true);
        assertThat(candidate(hash) && candidate(manifest)).isTrue();
        UUID id = receive(me.userId(), home, data);
        assertThat(candidate(hash)).isFalse();
        uploads.cancel(me.userId(), id);
        gc(true);
        UUID node = uploads.complete(me.userId(), receive(me.userId(), home, data)).nodeId();
        assertThat(candidate(manifest)).isFalse();
        jdbc.update("delete from file_versions where node_id=?", node);
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        gc(false);
        assertThat(file).exists();
        assertThat(hls).exists();
        when(clock.instant()).thenReturn(START.plus(2, DAYS));
        gc(false);
        assertThat(file).doesNotExist();
        assertThat(hls).doesNotExist();
    }

    @Test
    void historyTrashOtherOwnerAndOpenProtectEvenAfterGrace() throws Exception {
        UUID old = uploads.complete(me.userId(), receive(me.userId(), home, data)).nodeId();
        uploads.complete(me.userId(), receive(me.userId(), home, new byte[]{1}));
        files.trash(me, old);
        var other = members.createMember("gc-" + UUID.randomUUID(), "乙", "secret123");
        byte[] copy = {2};
        UUID source = uploads.complete(me.userId(), receive(me.userId(), home, copy)).nodeId();
        uploads.complete(other.getId(), receive(other.getId(), files.ensureUserHome(other).getId(), copy));
        jdbc.update("delete from file_versions where node_id=?", source);
        byte[] open = {3};
        receive(me.userId(), home, open);
        String manifest = Sha256.hex(hash.getBytes());
        derived.writeAtomic(manifest, 512, data);
        Path hls = GcInventoryTest.hls(derived, manifest);
        gc(true);
        when(clock.instant()).thenReturn(START.plus(2, DAYS));
        gc(false);
        for (byte[] bytes : List.of(data, new byte[]{1}, copy, open)) {
            String sha = Sha256.hex(bytes);
            assertThat(Sha256.hex(Files.readAllBytes(blobs.blobPath(sha)))).isEqualTo(sha);
            assertThat(candidate(sha)).isFalse();
        }
        assertThat(derived.thumbPath(manifest, 512)).hasBinaryContent(data);
        assertThat(hls).exists();
        assertThat(scrub.execute().getStatus().name()).isEqualTo("SUCCESS");
    }

    @Test
    void changedIdentityMissingAndUnknownFilesAreNotCollected() throws Exception {
        Path path = orphan();
        derived.writePosterAtomic(hash, data);
        Path bundle = GcInventoryTest.hls(derived, hash);
        gc(true);
        Files.delete(path);
        Files.write(path, data);
        Files.delete(derived.posterPath(hash));
        Files.writeString(bundle.resolve("保留"), "不可删");
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        gc(false);
        assertThat(path).exists();
        assertThat(bundle.resolve("保留")).exists();
        assertThat(jdbc.queryForList("select kind from gc_candidates where sha=?", String.class, hash)).containsExactly("BLOB");
    }

    @Test
    void referenceQueryFailureStopsDeletionAndInvalidatesEvidence() throws Exception {
        Path file = orphan();
        gc(true);
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        jdbc.execute("alter table version_chunks rename to unavailable_chunks");
        try {
            var id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
            jobs.forceRun(id);
            var failed = jobs.get(id).orElseThrow();
            assertThat(failed.getState()).isEqualTo("FAILED");
            assertThat(failed.getResult()).containsEntry("failed", 1);
            assertThat(failed.getError()).doesNotContain(hash, temp.toString(), "unavailable_chunks");
        } finally {
            jdbc.execute("alter table unavailable_chunks rename to version_chunks");
        }
        assertThat(candidate(hash)).as("保留异常前的候选以便核查").isTrue();
        gc(false);
        assertThat(file).exists();
        assertThat(jdbc.queryForObject("select first_seen from gc_candidates where sha=?", Timestamp.class, hash)
            .toInstant()).isEqualTo(START.plus(1, DAYS));
    }

    @Test
    void malformedOpenReferenceIsNotProofOfAbsence() throws Exception {
        Path file = orphan();
        gc(true);
        UUID upload = uploads.start(me.userId(), home, "旧会话", data.length, null);
        jdbc.update("update upload_sessions set chunk_hashes=jsonb_build_object('0',jsonb_build_object('hash',?::text)) where id=?",
            hash, upload);
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        try {
            UUID job = jobs.enqueue("storage.gc", Map.of("dryRun", false));
            jobs.forceRun(job);
            assertThat(file).hasBinaryContent(data);
            assertThat(jobs.get(job).orElseThrow().getState()).isEqualTo("FAILED");
        } finally {
            jdbc.update("delete from upload_sessions where id=?", upload);
        }
    }

    @Test
    void hlsPublicationLockAndMemberIdentityAreRechecked() throws Exception {
        Path bundle = GcInventoryTest.hls(derived, hash);
        Path part = bundle.resolve("source/seg_00000.ts");
        gc(true);
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        var checks = new AtomicInteger();
        doAnswer(call -> {
            assertThat(jdbc.queryForObject("""
                select exists(select 1 from pg_locks where pid=pg_backend_pid() and locktype='advisory'
                    and mode='ExclusiveLock' and granted and objsubid=1
                    and (classid::bigint << 32 | objid::bigint)=hashtextextended(?,0))
                """, Boolean.class, com.pnas.server.stream.TranscodeService.publicationLock(hash))).isTrue();
            if (checks.incrementAndGet() == 2) Files.writeString(part, "替换");
            return call.callRealMethod();
        }).when(evidence).referenced(new GcInventory.ObjectKey("HLS", hash, ""));
        gc(false);
        assertThat(checks).hasValue(2);
        assertThat(part).hasContent("替换");
        assertThat(candidate(hash)).isFalse();
    }

    @Test
    void refusesOverlappingBackupBeforeListingSource() throws Exception {
        Path file = orphan();
        gc(true);
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        jdbc.update("insert into outbound_backup_targets(name,path) values ('隔离测试',?)", file.getParent().toString());
        try {
            UUID id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
            jobs.forceRun(id);
            assertThat(jobs.get(id).orElseThrow().getState()).isEqualTo("FAILED");
            assertThat(file).hasBinaryContent(data);
        } finally {
            jdbc.update("delete from outbound_backup_targets where name='隔离测试'");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"策略", "引用", "计时", "身份"})
    void freshBatchRechecksChangesAfterObservation(String change) throws Exception {
        Path file = orphan();
        gc(true);
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        var observed = new AtomicBoolean();
        var nextBatch = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            var result = call.callRealMethod();
            GcInventory.PhysicalObject object = call.getArgument(0);
            if (object.key().sha().equals(hash)) observed.set(true);
            return result;
        }).when(evidence).observe(any(), any(), any());
        doAnswer(call -> {
            if (observed.compareAndSet(true, false)) {
                nextBatch.countDown();
                assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return call.callRealMethod();
        }).when(maintenance).tryExclusive();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var worker = pool.submit(() -> gc(false));
            try {
                assertThat(nextBatch.await(10, TimeUnit.SECONDS)).isTrue();
                switch (change) {
                    case "策略" -> jdbc.update("delete from app_settings where key='storage.policy'");
                    case "引用" -> receive(me.userId(), home, data);
                    case "计时" -> jdbc.update("update gc_candidates set first_seen=? where sha=?",
                        Timestamp.from(START.plus(1, DAYS)), hash);
                    case "身份" -> { Files.delete(file); Files.write(file, data); }
                }
            } finally {
                resume.countDown();
            }
            var result = worker.get(10, TimeUnit.SECONDS);
            if (change.equals("策略")) assertThat(result.get("skipReasons").toString()).contains("DISABLED");
            assertThat(file).hasBinaryContent(data);
        }
    }

    private String state(UUID id) {
        return jdbc.queryForObject("select state from upload_sessions where id=?", String.class, id);
    }

    @Test
    void idleUploadRechecksActivity() throws Exception {
        UUID idle = receive(me.userId(), home, data);
        UUID active = uploads.start(me.userId(), home, "新块", data.length, null);
        when(clock.instant()).thenReturn(START.plus(30, DAYS).minus(1, MICROS));
        gc(false);
        assertThat(state(idle)).isEqualTo("OPEN");
        when(clock.instant()).thenReturn(START.plus(30, DAYS));
        gc(true);
        assertThat(state(idle)).isEqualTo("OPEN");
        // 候选已选出、排他锁尚未取得时，用另一线程真实发布一块，不能按旧的活动时间取消。
        try (var pool = Executors.newSingleThreadExecutor()) {
            var first = new AtomicBoolean(true);
            doAnswer(call -> {
                if (first.getAndSet(false)) {
                    pool.submit(() -> uploads.acceptChunk(me.userId(), active, 0, new ByteArrayInputStream(data), hash))
                        .get(10, TimeUnit.SECONDS);
                }
                return call.callRealMethod();
            }).when(maintenance).tryExclusive();
            gc(false);
        }
        assertThat(state(idle)).isEqualTo("CANCELLED");
        assertThat(state(active)).isEqualTo("OPEN");
        assertThat(blobs.blobPath(hash)).exists();
    }

    private void waitingForTree() {
        await().pollInSameThread().until(() -> jdbc.queryForObject("""
            select exists(select 1 from pg_locks where not granted and locktype='advisory'
                and pg_backend_pid() = any(pg_blocking_pids(pid)))
            """, Boolean.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"源端", "任务"})
    void lostSessionAfterRecheckCannotUnlink(String kind) throws Exception {
        Path file = orphan();
        gc(true);
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        UUID id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
        String lockName = kind.equals("源端") ? "pnas:source-maintenance" : "pnas:maintenance-job:" + id;
        var reads = new AtomicInteger();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (reads.incrementAndGet() == 2) {
                assertThat(jdbc.queryForObject("""
                    select pg_terminate_backend(pid,5000) from pg_locks where locktype='advisory'
                      and mode='ExclusiveLock' and granted and objsubid=1
                      and (classid::bigint << 32 | objid::bigint)=hashtextextended(?,0)
                    """, Boolean.class, lockName)).isTrue();
            }
            return result;
        }).when(evidence).referenced(new GcInventory.ObjectKey("BLOB", hash, ""));
        jobs.forceRun(id);
        assertThat(reads).hasValue(2);
        assertThat(file).hasBinaryContent(data);
        assertThat(jobs.get(id).orElseThrow().getState()).isNotEqualTo("SUCCESS");
    }

    @Test
    void restartCannotAdoptReplacementSourceEvenWithACompleteLayout() throws Exception {
        Path root = temp.toRealPath();
        Path source = root.resolve("restart");
        var props = new PnasProperties(source, null, null, null, null);
        var before = new GcInventory(props, new FileBlobStore(source), new DerivedStore(props), jdbc);
        jdbc.update("delete from app_settings where key='storage.policy'");
        jdbc.update("delete from gc_source");
        try {
            assertThatThrownBy(before::verifySource).isInstanceOf(IOException.class);
            bindTestSource(source);
            before.verifySource();
            Path former = Files.move(source, root.resolve("detached"));
            var after = new GcInventory(props, new FileBlobStore(source), new DerivedStore(props), jdbc);
            var marker = ".pnas-source-" + jdbc.queryForObject("select source_id from gc_source", UUID.class);
            Files.copy(former.resolve(marker), source.resolve(marker));
            assertThatThrownBy(() -> after.scan().toList()).isInstanceOf(IOException.class);
            jdbc.update("update gc_source set device=device+1");
            assertThatThrownBy(after::verifySource).isInstanceOf(IOException.class).hasMessageContaining("设备");
        } finally {
            jdbc.update("delete from gc_source");
            bindTestSource(root);
        }
    }

    @Test
    void missingMarkerAndRestoredBindingCannotInheritTheGracePeriod() throws Exception {
        Path file = orphan();
        gc(true);
        when(clock.instant()).thenReturn(START.plus(24, HOURS));
        Path marker = temp.resolve(".pnas-source-" + jdbc.queryForObject("select source_id from gc_source", UUID.class));
        assertThatThrownBy(() -> jdbc.update("delete from gc_source"))
            .isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("关闭两项实删");
        Path moved = Files.move(marker, temp.resolve(UUID.randomUUID().toString()));
        try {
            UUID id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
            jobs.forceRun(id);
            assertThat(jobs.get(id).orElseThrow().getState()).isEqualTo("FAILED");
            assertThat(file).hasBinaryContent(data);
        } finally {
            Files.move(moved, marker);
        }
        gc(true);
        when(clock.instant()).thenReturn(START.plus(48, HOURS));
        jdbc.update("delete from app_settings where key='storage.policy'");
        jdbc.update("delete from gc_source");
        bindTestSource(temp.toRealPath());
        gc(true);
        enableGc();
        when(clock.instant()).thenReturn(START.plus(72, HOURS).minus(1, MICROS));
        gc(false);
        assertThat(file).hasBinaryContent(data);
        when(clock.instant()).thenReturn(START.plus(72, HOURS));
        gc(false);
        assertThat(file).doesNotExist();
    }

    @Test
    void staleDueListMustReloadCommittedResultAfterManualRetry() throws Exception {
        UUID upload = receive(me.userId(), home, data);
        when(clock.instant()).thenReturn(START.plus(30, DAYS));
        UUID barrier = jobs.enqueue("trash.expire", Map.of(), 10, 0);
        UUID id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
        var selected = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        // 队首任务进入汇总，确保同一批列表已经预取 attempt=0、result=null 的 GC。
        doAnswer(call -> {
            selected.countDown();
            assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(audit).record(any(), eq("TRASH_EXPIRE"), eq("JOB"), eq(barrier.toString()), any());
        doThrow(new IOException("模拟取消上传后的扫描中断")).doCallRealMethod().when(inventory).scan();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var batch = worker.submit(jobs::runDue);
            int committed;
            try {
                assertThat(selected.await(10, TimeUnit.SECONDS)).isTrue();
                jobs.forceRun(id);
                assertThat(state(upload)).isEqualTo("CANCELLED");
                var failed = jobs.get(id).orElseThrow();
                assertThat(failed.getState()).isEqualTo("FAILED");
                committed = (int) failed.getResult().get("cancelledUploads");
                assertThat(committed).isPositive();
                jobs.retry(id);
                assertThat(jobs.get(id).orElseThrow().getAttempt()).isZero();
            } finally {
                resume.countDown();
            }
            assertThat(batch.get(15, TimeUnit.SECONDS)).isEqualTo(2);
            var retried = jobs.get(id).orElseThrow();
            assertThat(retried.getState()).isEqualTo("SUCCESS");
            assertThat(retried.getAttempt()).isOne();
            assertThat(retried.getResult()).containsEntry("cancelledUploads", committed)
                .containsEntry("attemptDelta", Map.of("deleted", 0, "deletedBytes", 0, "cancelledUploads", 0));
        }
    }

    @Test
    void committedExpirySurvivesLaterScanFailureAndRetry() throws Exception {
        UUID upload = receive(me.userId(), home, data);
        when(clock.instant()).thenReturn(START.plus(30, DAYS));
        doThrow(new IOException("模拟扫描中断")).doCallRealMethod().when(inventory).scan();
        UUID id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
        jobs.forceRun(id);
        assertThat(state(upload)).isEqualTo("CANCELLED");
        var failed = jobs.get(id).orElseThrow();
        assertThat(failed.getState()).isEqualTo("FAILED");
        int committed = (int) failed.getResult().get("cancelledUploads");
        assertThat(committed).isPositive();
        jobs.forceRun(id);
        var success = jobs.get(id).orElseThrow();
        assertThat(success.getState()).isEqualTo("SUCCESS");
        assertThat(success.getResult()).containsEntry("cancelledUploads", committed);
        assertThat(success.getResult().get("attemptDelta")).isEqualTo(Map.of("deleted", 0,
            "deletedBytes", 0, "cancelledUploads", 0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"deleted", "cancelledUploads"})
    void lostCommitAcknowledgementKeepsCommittedBatch(String effect) throws Exception {
        boolean deleting = effect.equals("deleted");
        Path file = deleting ? orphan() : null;
        UUID upload = deleting ? null : receive(me.userId(), home, data);
        gc(true);
        when(clock.instant()).thenReturn(START.plus(deleting ? 1 : 30, DAYS));
        UUID id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
        var lost = new AtomicBoolean();
        doAnswer(call -> {
            call.callRealMethod();
            Map<String, Object> result = call.getArgument(4);
            if (((Number) result.get(effect)).longValue() > 0 && !lost.get()) {
                // PostgreSQL 真正提交任务进度与批次审计后，事务模板尚未向处理器返回。
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() {
                        lost.set(true);
                        throw new IllegalStateException("模拟提交回执丢失");
                    }
                });
            }
            return null;
        }).when(audit).record(any(), eq("STORAGE_GC_BATCH"), eq("JOB"), eq(id.toString()), any());
        jobs.forceRun(id);
        assertThat(lost).isTrue();
        if (deleting) assertThat(file).doesNotExist();
        else assertThat(state(upload)).isEqualTo("CANCELLED");
        var failed = jobs.get(id).orElseThrow();
        assertThat(failed.getState()).isEqualTo("FAILED");
        var batch = jdbc.queryForMap("""
            select (detail->>'deleted')::int as deleted, (detail->>'deletedBytes')::int as "deletedBytes",
                   (detail->>'cancelledUploads')::int as "cancelledUploads"
            from audit_events where action='STORAGE_GC_BATCH' and resource_id=? and (detail->>?)::int > 0
            """, id.toString(), effect);
        assertThat(failed.getResult()).containsAllEntriesOf(batch).containsEntry("failed", 1)
            .containsEntry("attemptDelta", batch);
        assertThat(jdbc.queryForObject("""
            select detail = j.result from audit_events a join jobs j on a.resource_id=j.id::text
            where a.action='STORAGE_GC' and j.id=?
            """, Boolean.class, id)).isTrue();
        jobs.forceRun(id);
        var retried = jobs.get(id).orElseThrow();
        assertThat(retried.getState()).isEqualTo("SUCCESS");
        assertThat(retried.getResult()).containsAllEntriesOf(batch).containsEntry("attemptDelta",
            Map.of("deleted", 0, "deletedBytes", 0, "cancelledUploads", 0));
    }

    @Test
    void rolledBackExpiryIsNotReportedAsCommitted() {
        UUID upload = receive(me.userId(), home, data);
        when(clock.instant()).thenReturn(START.plus(30, DAYS));
        doThrow(new IllegalStateException("模拟批次审计失败")).when(audit)
            .record(any(), eq("STORAGE_GC_BATCH"), any(), any(), any());
        UUID id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
        jobs.forceRun(id);
        assertThat(state(upload)).isEqualTo("OPEN");
        var failed = jobs.get(id).orElseThrow();
        assertThat(failed.getState()).isEqualTo("FAILED");
        assertThat(failed.getResult()).containsEntry("cancelledUploads", 0);
        assertThat(jdbc.queryForObject("select detail->>'cancelledUploads' from audit_events where action='STORAGE_GC' and resource_id=?",
            String.class, id.toString())).isEqualTo("0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"源端", "任务"})
    void lostLeaseBetweenHlsMembersStopsAtNextUnlink(String kind) throws Exception {
        Path bundle = GcInventoryTest.hls(derived, hash);
        Path first = bundle.resolve("source/seg_00000.ts");
        gc(true);
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        UUID id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
        String lockName = kind.equals("源端") ? "pnas:source-maintenance" : "pnas:maintenance-job:" + id;
        var killed = new AtomicBoolean();
        doAnswer(call -> {
            @SuppressWarnings("unchecked")
            var acquired = (Optional<MaintenanceLock.Lease>) call.callRealMethod();
            return acquired.map(lease -> new MaintenanceLock.Lease() {
                public void close() { lease.close(); }
                public int verifyExclusive() {
                    if (Files.notExists(first) && killed.compareAndSet(false, true)) {
                        assertThat(jdbc.queryForObject("""
                            select pg_terminate_backend(pid,5000) from pg_locks where locktype='advisory'
                              and mode='ExclusiveLock' and granted and objsubid=1
                              and (classid::bigint << 32 | objid::bigint)=hashtextextended(?,0)
                            """, Boolean.class, lockName)).isTrue();
                    }
                    return lease.verifyExclusive();
                }
            });
        }).when(maintenance).tryExclusive();
        jobs.forceRun(id);
        assertThat(first).doesNotExist();
        assertThat(bundle.resolve("source/index.m3u8")).exists();
        assertThat(bundle.resolve("master.m3u8")).exists();
        assertThat(killed).isTrue();
        assertThat(jobs.get(id).orElseThrow().getState()).isEqualTo("FAILED");
    }

    @Test
    void committedBatchSurvivesInterruptionAndRetryDoesNotCountMissingBytes() throws Exception {
        for (int i = 0; i < 102; i++) derived.writePosterAtomic(Sha256.hex(("海报" + i).getBytes()), data);
        gc(true);
        when(clock.instant()).thenReturn(START.plus(1, DAYS));
        UUID id = jobs.enqueue("storage.gc", Map.of("dryRun", false));
        var removed = new AtomicInteger();
        var committedBytes = new AtomicLong();
        var retryBytes = new AtomicLong();
        doAnswer(call -> {
            Object success = call.callRealMethod();
            assertThat(success).isEqualTo(true);
            int n = removed.incrementAndGet();
            if (n == 101) throw new AssertionError("模拟断电");
            (n < 101 ? committedBytes : retryBytes).addAndGet(call.<GcInventory.PhysicalObject>getArgument(0).bytes());
            return success;
        }).when(inventory).delete(any(), any());
        assertThatThrownBy(() -> jobs.forceRun(id)).isInstanceOf(AssertionError.class).hasMessage("模拟断电");
        var interrupted = jobs.get(id).orElseThrow();
        assertThat(interrupted.getState()).isEqualTo("RUNNING");
        assertThat(interrupted.getResult()).containsEntry("deleted", 100);
        assertThat(jdbc.queryForList("""
            select id from audit_events where resource_id=? and action='STORAGE_GC_BATCH' and detail->>'deleted'='100'
            """, id.toString())).hasSize(1);
        jobs.runDue();
        var retried = jobs.get(id).orElseThrow();
        assertThat(retried.getState()).isEqualTo("SUCCESS");
        assertThat(retried.getResult()).containsEntry("deleted", removed.get() - 1)
            .containsEntry("deletedBytes", (int) (committedBytes.get() + retryBytes.get()));
        assertThat(retried.getResult().get("attemptDelta")).isEqualTo(Map.of("deleted", removed.get() - 101,
            "deletedBytes", (int) retryBytes.get(), "cancelledUploads", 0));
        assertThat(jdbc.queryForObject("select (detail->>'deleted')::int from audit_events where action='STORAGE_GC' and resource_id=?",
            Integer.class, id.toString())).isEqualTo(removed.get() - 1);
        assertThat(gc(false)).containsEntry("deletedBytes", 0);
    }

    @Test
    void aPreviewAndARealRunCannotEraseEachOthersScanEvidence() throws Exception {
        orphan();
        UUID preview = jobs.enqueue("storage.gc", Map.of("dryRun", true));
        UUID real = jobs.enqueue("storage.gc", Map.of("dryRun", false));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var worker = tx.execute(status -> {
                tree.acquire();
                var future = pool.submit(() -> jobs.forceRun(preview));
                waitingForTree();
                jobs.forceRun(real);
                assertThat(jobs.get(real).orElseThrow().getState()).isEqualTo("QUEUED");
                return future;
            });
            worker.get(10, TimeUnit.SECONDS);
        }
        assertThat(jobs.get(preview).orElseThrow().getState()).isEqualTo("SUCCESS");
        jobs.forceRun(real);
        assertThat(jobs.get(real).orElseThrow().getState()).isEqualTo("SUCCESS");
        assertThat(candidate(hash)).isTrue();
    }

    @Test
    void interruptedMaintenanceCanResume() throws Exception {
        orphan();
        UUID ordinary = jdbc.queryForObject("insert into jobs(type,state) values ('other','RUNNING') returning id", UUID.class);
        UUID trash = jobs.enqueue("trash.expire", Map.of());
        UUID id = jobs.enqueue("storage.gc", Map.of());
        jdbc.update("update jobs set state='RUNNING', attempt=1 where id in (?,?)", id, trash);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var worker = tx.execute(status -> {
                tree.acquire();
                var future = pool.submit(jobs::runDue);
                waitingForTree();
                assertThat(jobs.runDue()).isZero();
                return future;
            });
            worker.get(10, TimeUnit.SECONDS);
        }
        for (UUID job : List.of(id, trash)) {
            assertThat(jobs.get(job).orElseThrow().getState()).isEqualTo("SUCCESS");
            assertThat(jobs.get(job).orElseThrow().getAttempt()).isEqualTo(2);
        }
        assertThat(jobs.get(ordinary).orElseThrow().getState()).isEqualTo("RUNNING");
    }
}
