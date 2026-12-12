package com.pnas.server.blobstore;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.backup.scrub.ScrubService;
import com.pnas.server.common.MutationLock;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.NodesController;
import com.pnas.server.files.TreeTransferService;
import com.pnas.server.files.UploadService;
import com.pnas.server.files.VersionService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.job.domain.Job;
import com.pnas.server.media.MediaController;
import com.pnas.server.media.MediaIngestService;
import com.pnas.server.media.job.MediaThumbHandler;
import com.pnas.server.media.testfixtures.TestImages;
import com.pnas.server.stream.LibraryService;
import com.pnas.server.stream.domain.LibraryType;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class MaintenanceLockIntegrationTest extends AbstractIntegrationTest {
    @Autowired MaintenanceLock lock;
    @Autowired TransactionTemplate tx;
    @Autowired HikariDataSource pool;
    @Autowired UploadService uploads;
    @Autowired FilesService files;
    @Autowired NodesController nodes;
    @Autowired TreeTransferService transfers;
    @Autowired VersionService history;
    @Autowired UserRepository users;
    @Autowired ScrubService scrub;
    @Autowired LibraryService libraries;
    @Autowired FileVersionRepository versions;
    @Autowired MediaController media;
    @Autowired MediaIngestService ingest;
    @Autowired MediaThumbHandler thumbs;
    @Autowired JdbcTemplate jdbc;
    @SpyBean MutationLock tree;
    @SpyBean BlobStore blobs;
    @SpyBean DerivedStore derived;

    private SessionPrincipal me;
    private UUID root;
    private final byte[] data = {1, 3, 5};
    private final String hash = Sha256.hex(data);

    @BeforeEach
    void setup() {
        var user = users.findByUsername("admin").orElseThrow();
        me = new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), UUID.randomUUID());
        root = files.createDir(me, null, "维护-" + UUID.randomUUID()).id();
    }

    private UUID start() {
        return uploads.start(me.userId(), root, "测试.mp4", data.length, null);
    }

    private UUID upload() {
        UUID id = start();
        uploads.acceptChunk(me.userId(), id, 0, new ByteArrayInputStream(data), hash);
        return uploads.complete(me.userId(), id).nodeId();
    }

    private void assertFree() {
        try (var exclusive = lock.tryExclusive().orElseThrow()) {
            assertProtected();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void activeUseDefersGc(boolean rollback) throws Exception {
        upload(); // 已存在的同一块也要保护，不能只锁首次落盘。
        var id = start();
        // 预检、去重后的 OPEN 哈希登记及 complete 都必须先于树锁，且保护到事务结束。
        var target = probeTreeLock();
        doAnswer(call -> {
            assertProtected();
            var result = call.callRealMethod();
            assertProtected();
            return result;
        }).when(blobs).store(any(), eq((long) data.length), eq(hash));
        uploads.acceptChunk(me.userId(), id, 0, new ByteArrayInputStream(data), hash);
        verify(blobs, times(2)).store(any(), eq((long) data.length), eq(hash));
        assertFree();
        tx.executeWithoutResult(status -> {
            uploads.complete(me.userId(), id);
            assertProtected();
            if (rollback) status.setRollbackOnly();
        });
        verify(target, times(3)).acquire();
        assertFree();
    }

    @Test
    void copyAndRollbackProtectManifestsBeforeTakingTheTreeLock() {
        var file = upload();
        assertThat(upload()).isEqualTo(file);
        var target = probeTreeLock();
        transfers.copy(me, file, root, "副本.mp4");
        assertFree();
        history.rollback(me, file, 1, 2);
        assertFree();
        verify(target, times(2)).acquire();
    }

    private MutationLock probeTreeLock() {
        MutationLock target = AopTestUtils.getUltimateTargetObject(tree);
        clearInvocations(target);
        doAnswer(call -> {
            assertProtected();
            checkBeforeCommit();
            return call.callRealMethod();
        }).when(target).acquire();
        return target;
    }

    private void checkBeforeCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void beforeCommit(boolean readOnly) {
                assertProtected();
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lostSessionBlocksReuseAndLocalGcUntilOldReadersClose(boolean probeFirst) throws Exception {
        var last = lock.shared();
        try (var other = lock.shared()) {
            // 只断开本次测试租约实际使用的 Testcontainers 后端，不按全局锁名批量查杀。
            var session = (Connection) ReflectionTestUtils.getField(lock, "readers");
            int pid;
            try (var statement = session.createStatement(); var rows = statement.executeQuery("select pg_backend_pid()")) {
                assertThat(rows.next()).isTrue();
                pid = rows.getInt(1);
            }
            assertThat(jdbc.queryForObject("""
                select pg_terminate_backend(pid, 5000) from pg_locks
                where pid=? and locktype='advisory' and mode='ShareLock' and granted
                  and (classid::bigint << 32 | objid::bigint) = hashtextextended('pnas:source-maintenance', 0)
                """, Boolean.class, pid)).isTrue();
            if (probeFirst) assertProtected();
            assertThatThrownBy(() -> {
                try (var unexpected = lock.shared()) { /* 红灯时也归还误发的租约 */ }
            }).isInstanceOf(DataAccessResourceFailureException.class);
            assertProtected();
            other.close();
            assertProtected();
        } finally {
            // 已断连的最后一个旧租约仍须报告解锁失败，但不能留下计数。
            assertThatThrownBy(last::close).isInstanceOf(DataAccessResourceFailureException.class);
        }
        assertFree();
        try (var recovered = lock.shared()) {
            assertProtected();
            Boolean acquired = tx.execute(status -> jdbc.queryForObject(
                "select pg_try_advisory_xact_lock(hashtextextended('pnas:source-maintenance', 0))", Boolean.class));
            assertThat(acquired).isFalse();
        }
        assertFree();
    }

    @Test
    void nestedVersionReadDoesNotQueueBehindAnExclusiveWaiter() throws Exception {
        var version = versions.findByNodeIdAndVersionNo(upload(), 1).orElseThrow().getId();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> waiter;
            try (var outer = lock.shared()) {
                // 模拟外部阻塞式排他等待者。GC 本身只允许 try，嵌套读取不能再去另一会话排队。
                var pid = new CompletableFuture<Integer>();
                waiter = workers.submit(() -> tx.executeWithoutResult(status -> {
                    pid.complete(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                    jdbc.execute("set local lock_timeout='12s'");
                    jdbc.execute("select pg_advisory_xact_lock(hashtextextended('pnas:source-maintenance', 0))");
                }));
                int backend = pid.get(5, TimeUnit.SECONDS);
                await().atMost(5, TimeUnit.SECONDS).until(() -> jdbc.queryForObject(
                    "select exists(select 1 from pg_locks where pid=? and locktype='advisory' and not granted)",
                    Boolean.class, backend));
                var nested = workers.submit(() -> {
                    try (var in = files.openVersion(version)) {
                        return in.readAllBytes();
                    }
                });
                assertThat(nested.get(3, TimeUnit.SECONDS)).isEqualTo(data);
                assertThat(waiter.isDone()).isFalse();
            }
            waiter.get(5, TimeUnit.SECONDS);
        }
        assertFree();
    }

    @Test
    void thumbnailGenerationAndReadingAreProtected() throws Exception {
        byte[] image = TestImages.plainJpeg(31, 17);
        UUID id = uploads.start(me.userId(), root, "照片.jpg", image.length, null);
        uploads.acceptChunk(me.userId(), id, 0, new ByteArrayInputStream(image), Sha256.hex(image));
        UUID file = uploads.complete(me.userId(), id).nodeId();
        var version = versions.findByNodeIdAndVersionNo(file, 1).orElseThrow();
        UUID asset = ingest.ingest(file, version.getId()).orElseThrow().assetId();
        String sha = version.getManifestSha256();
        doAnswer(call -> {
            assertProtected();
            return call.callRealMethod();
        }).when(derived).writeAtomic(eq(sha), anyInt(), any());
        for (int size : new int[]{256, 512}) {
            var job = new Job();
            job.setPayload(Map.of("nodeId", file.toString(), "versionId", version.getId().toString(), "size", size));
            thumbs.run(job);
        }
        verify(derived, times(2)).writeAtomic(eq(sha), anyInt(), any());
        assertFree();
        doAnswer(call -> {
            assertProtected();
            return call.callRealMethod();
        }).when(derived).open(sha, 256);
        assertThat(media.thumb(me, asset, 256, null).getBody()).isNotEmpty();
        assertFree();
    }

    private void assertProtected() {
        var exclusive = lock.tryExclusive();
        try {
            assertThat(exclusive).isEmpty();
        } finally {
            exclusive.ifPresent(MaintenanceLock.Lease::close);
        }
    }

    @Test
    void scrubProtectsActualBlockRead() throws Exception {
        upload();
        doAnswer(call -> {
            assertProtected();
            return call.callRealMethod();
        }).when(blobs).open(hash);
        scrub.execute();
        verify(blobs).open(hash);
        assertFree();
    }

    @Test
    void posterGenerationCommitAndReadAreProtected() throws Exception {
        upload();
        UUID library = libraries.create(me, new LibraryService.LibraryInput("库-" + root, root, LibraryType.MOVIE, Map.of())).id();
        libraries.scan(library);
        UUID item = libraries.listItems(me, library, null).getFirst().id();
        doAnswer(call -> {
            assertProtected();
            checkBeforeCommit();
            return call.callRealMethod();
        }).when(derived).posterExists(anyString());
        libraries.uploadPoster(me, library, item, TestImages.plainJpeg(28, 14));
        assertFree();
        doAnswer(call -> {
            assertProtected();
            return call.callRealMethod();
        }).when(derived).openPoster(anyString());
        assertThat(libraries.readPoster(me, library, item).bytes()).isNotEmpty();
        verify(derived).posterExists(anyString());
        verify(derived).openPoster(anyString());
        assertFree();
    }

    @Test
    void cancelledAndConcurrentDownloadsDoNotPinPoolConnections() throws Exception {
        UUID file = upload();
        nodes.content(me, file, null); // MVC 可能根本不调用回调。
        assertFree();
        int count = pool.getMaximumPoolSize() * 2;
        var writing = new CountDownLatch(count);
        var resume = new CountDownLatch(1);
        var interrupted = new OutputStream() {
            @Override public void write(int b) throws IOException {
                writing.countDown();
                try {
                    assertThat(resume.await(20, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                throw new IOException("响应中断");
            }
        };
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<Future<?>>();
            try {
                for (int i = 0; i < count; i++) {
                    tasks.add(workers.submit(() -> {
                        var body = nodes.content(me, file, null).getBody();
                        assertThatThrownBy(() -> body.writeTo(interrupted)).isInstanceOf(IOException.class).hasMessage("响应中断");
                    }));
                }
                assertThat(writing.await(15, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
                assertThat(jdbc.queryForObject("""
                    select count(*) from pg_locks where locktype='advisory' and mode='ShareLock' and granted
                        and (classid::bigint << 32 | objid::bigint) = hashtextextended('pnas:source-maintenance', 0)
                    """, Integer.class)).isOne();
                assertProtected();
            } finally {
                resume.countDown();
            }
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
        }
        assertFree();
    }

    @Test
    void failedSeekPreservesPrimaryCauseAndReleasesLease() throws Exception {
        UUID file = upload();
        var part = mock(InputStream.class);
        var seek = new IOException("定位失败");
        var close = new IOException("关闭失败");
        doThrow(seek).when(part).skipNBytes(1);
        doAnswer(call -> {
            assertProtected();
            throw close;
        }).when(part).close();
        doAnswer(call -> {
            assertProtected();
            return part;
        }).when(blobs).open(hash);
        var body = nodes.content(me, file, "bytes=1-").getBody();
        assertThatThrownBy(() -> body.writeTo(OutputStream.nullOutputStream())).isSameAs(seek).hasSuppressedException(close);
        assertFree();
    }
}
