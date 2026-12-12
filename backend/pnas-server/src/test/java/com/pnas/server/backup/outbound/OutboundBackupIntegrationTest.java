package com.pnas.server.backup.outbound;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.job.JobService;
import com.pnas.server.job.domain.Job;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "pnas.jobs.scheduler-enabled=false", "pnas.security.require-tls=false",
    "pnas.bootstrap.admin-username=admin", "pnas.bootstrap.admin-password=admin-secret"
})
@AutoConfigureMockMvc
@DirtiesContext
@Testcontainers
class OutboundBackupIntegrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("pnas.data-dir", () -> "build/test-data/outbound-" + System.nanoTime());
        // JDBC 从宿主机连映射端口，容器内 pg_dump 直接连 5432。保留原样传入的 snapshot 参数。
        registry.add("pnas.backup.pg-dump-command", () -> List.of(
            "docker", "exec", POSTGRES.getContainerId(), "pg_dump", "-h", "127.0.0.1", "-p", "5432"));
    }

    private static final String TARGETS = "/api/v1/backup/outbound/targets";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JobService jobs;
    @Autowired OutboundBackupService backup;
    @Autowired PnasProperties properties;
    @Autowired OutboundSnapshotStore snapshots;
    @Autowired MaintenanceLock lock;
    @SpyBean BlobStore source;
    @TempDir Path temp;

    private Auth admin;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("delete from jobs where type = 'backup.outbound'");
        jdbc.update("delete from outbound_backup_targets");
        jdbc.update("delete from notifications where category = 'OUTBOUND_BACKUP_FAILED'");
        admin = login("admin", "admin-secret");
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
    void allEndpointsRequireAdmin() throws Exception {
        String username = "outbound-member";
        perform(admin, post("/api/v1/users"), Map.of(
            "username", username, "displayName", "Member", "password", "member-secret"))
            .andExpect(status().isOk());
        Auth member = login(username, "member-secret");
        String id = UUID.randomUUID().toString();

        perform(member, get(TARGETS), null).andExpect(status().isForbidden());
        perform(member, post(TARGETS), Map.of()).andExpect(status().isForbidden());
        perform(member, patch(TARGETS + "/" + id), Map.of()).andExpect(status().isForbidden());
        perform(member, delete(TARGETS + "/" + id), null).andExpect(status().isForbidden());
        perform(member, post(TARGETS + "/" + id + "/run"), null).andExpect(status().isForbidden());
        perform(member, get(TARGETS + "/" + id + "/runs"), null).andExpect(status().isForbidden());
    }

    @Test
    void rejectsOverlappingRelativeAndEscapingPaths() throws Exception {
        Path source = properties.dataDir().toAbsolutePath();
        Path target = temp.resolve("backup");
        create(target, 7);
        for (Path invalid : List.of(source, source.getParent(), source.resolve("nested"), target,
            target.resolve("nested"), temp, Path.of("relative"), temp.resolve("../escape"))) {
            perform(admin, post(TARGETS), Map.of("name", UUID.randomUUID().toString(), "path", invalid.toString()))
                .andExpect(status().isBadRequest());
        }
        Path alias = Files.createSymbolicLink(temp.resolve("alias"), source.toRealPath());
        perform(admin, post(TARGETS), Map.of("name", "alias", "path", alias.resolve("nested").toString()))
            .andExpect(status().isBadRequest());
    }

    @Test
    void createsListsUpdatesAndDeletesTargetsWithAudit() throws Exception {
        Path path = temp.resolve("target");
        String id = create(path, 7);
        perform(admin, post(TARGETS), Map.of("name", path.getFileName().toString(), "path", temp.resolve("other").toString()))
            .andExpect(status().isConflict());
        perform(admin, patch(TARGETS + "/" + id), Map.of("intervalHours", 0)).andExpect(status().isBadRequest());
        perform(admin, patch(TARGETS + "/" + id), Map.of("retentionCount", 0)).andExpect(status().isBadRequest());
        JsonNode updated = read(perform(admin, patch(TARGETS + "/" + id), Map.of(
            "retentionCount", 2, "intervalHours", 1, "enabled", false)).andExpect(status().isOk()).andReturn());
        assertThat(updated.path("path").asText()).isEqualTo(canonical(path).toString());
        assertThat(updated.path("retentionCount").asInt()).isEqualTo(2);
        assertThat(updated.path("intervalHours").asInt()).isEqualTo(1);
        assertThat(updated.path("enabled").asBoolean()).isFalse();

        JsonNode listed = read(perform(admin, get(TARGETS), null).andExpect(status().isOk()).andReturn());
        assertThat(listed.get(0).path("id").asText()).isEqualTo(id);
        Files.createDirectories(path);
        Path restoreFile = Files.writeString(path.resolve("restore-file"), "keep");
        perform(admin, delete(TARGETS + "/" + id), null).andExpect(status().isNoContent());
        assertThat(restoreFile).hasContent("keep");
        assertThat(jdbc.queryForList("select action from audit_events where resource_id = ?",
            String.class, id)).contains("OUTBOUND_TARGET_CREATE", "OUTBOUND_TARGET_UPDATE", "OUTBOUND_TARGET_DELETE");
        perform(admin, get(TARGETS + "/" + id + "/runs"), null).andExpect(status().isNotFound());
    }

    @Test
    void schedulesEnabledDueTargetsOnceAndHonorsTheirInterval() throws Exception {
        String due = create(temp.resolve("due"), 7);
        String disabled = create(temp.resolve("disabled"), 7);
        perform(admin, patch(TARGETS + "/" + disabled), Map.of("enabled", false)).andExpect(status().isOk());
        String recent = create(temp.resolve("recent"), 7);
        jdbc.update("update outbound_backup_targets set last_run_at = now() where id = ?", UUID.fromString(recent));

        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> scheduleWhenReady(start));
            var second = executor.submit(() -> scheduleWhenReady(start));
            start.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
        assertThat(outboundJobs()).singleElement().satisfies(job -> {
            assertThat(job.getState()).isEqualTo(Job.QUEUED);
            assertThat(job.getPayload()).containsEntry("targetId", due).containsEntry("triggerMode", "SCHEDULED");
        });

        jobs.runDue();
        assertThat(runs(due)).singleElement().satisfies(run -> {
            assertThat(run.path("triggerMode").asText()).isEqualTo("SCHEDULED");
            assertThat(run.path("status").asText()).isEqualTo("SUCCESS");
        });
        backup.enqueueDue(Instant.now());
        assertThat(outboundJobs()).hasSize(1);

        jdbc.update("update outbound_backup_targets set last_run_at = now() - interval '25 hours' where id = ?",
            UUID.fromString(recent));
        backup.enqueueDue(Instant.now());
        assertThat(outboundJobs()).filteredOn(job -> Job.QUEUED.equals(job.getState()))
            .singleElement().satisfies(job -> assertThat(job.getPayload()).containsEntry("targetId", recent));
    }

    @Test
    void serializesBackupAttemptsForOneTarget() throws Exception {
        Path root = canonical(temp.resolve("target"));
        UUID id = UUID.fromString(create(root, 1));
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                start.await();
                return backup.execute(id, OutboundTriggerMode.MANUAL);
            });
            var second = executor.submit(() -> {
                start.await();
                return backup.execute(id, OutboundTriggerMode.MANUAL);
            });
            start.countDown();
            var results = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)).stream()
                .sorted(java.util.Comparator.comparing(OutboundBackupRun::getStartedAt)).toList();
            assertThat(results.getLast().getStartedAt()).isAfterOrEqualTo(results.getFirst().getFinishedAt());
            assertThat(results.getFirst().getPrunedSnapshots()).isZero();
            assertThat(results.getLast().getPrunedSnapshots()).isEqualTo(1);
            assertThat(root.resolve("snapshots").resolve(results.getLast().getSnapshotId())).exists();
        }
    }

    @Test
    void symlinkedTargetSubdirectoryCannotWriteToSource() throws Exception {
        Path root = Files.createDirectory(temp.resolve("target"));
        String id = create(root, 1);
        Path sourceTmp = properties.dataDir().resolve("tmp").toRealPath();
        Files.createSymbolicLink(root.resolve(".tmp"), sourceTmp);
        UUID jobId = enqueue(id);
        jobs.runDue();

        assertThat(jobs.get(jobId).orElseThrow().getState()).isEqualTo(Job.FAILED);
        assertThat(runs(id).get(0).path("status").asText()).isEqualTo("FAILED");
        assertThat(sourceTmp).isEmptyDirectory();
    }

    private Void scheduleWhenReady(CountDownLatch start) throws InterruptedException {
        start.await();
        backup.enqueueDue(Instant.now());
        return null;
    }

    private List<Job> outboundJobs() {
        return jobs.list(null).stream().filter(job -> job.getType().equals("backup.outbound")).toList();
    }

    @Test
    void snapshotHoldsLeaseThroughLastCopy() throws Exception {
        var hashes = List.of(upload("快照甲"), upload("快照乙")).stream().sorted().toList();
        var copying = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var run = new OutboundBackupRun(UUID.randomUUID(), OutboundTriggerMode.MANUAL);
        doAnswer(call -> {
            copying.countDown();
            assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(source).open(hashes.getLast());
        try (var worker = Executors.newSingleThreadExecutor()) {
            var result = worker.submit(() -> {
                snapshots.publish(temp, 1, run);
                return run.getBlobsCopied();
            });
            try {
                assertThat(copying.await(15, TimeUnit.SECONDS)).isTrue();
                assertThat(run.getDbBytes()).isPositive();
                assertThat(run.getBlobsCopied()).isEqualTo(run.getBlobsTotal() - 1);
                assertProtected();
            } finally {
                resume.countDown();
            }
            assertThat(result.get(15, TimeUnit.SECONDS)).isEqualTo(2);
            lock.tryExclusive().orElseThrow().close();
        } finally {
            unreference(hashes.getFirst(), hashes.getLast());
        }
    }

    @Test
    void backsUpRealSqlReusesVerifiedBlobsAndRepairsCorruption() throws Exception {
        UUID other = UUID.randomUUID();
        jdbc.execute("create schema unrelated");
        jdbc.execute("create table unrelated.gc_source (id uuid)");
        jdbc.update("insert into unrelated.gc_source values (?)", other);
        UUID binding = UUID.randomUUID();
        jdbc.update("""
            insert into gc_source(source_id,device,root_inode,marker_inode,blobs_inode,derived_inode,thumbs_inode)
            values (?,1,2,3,4,5,6)
            """, binding);
        String hash = upload("first");
        Path root = canonical(temp.resolve("target"));
        String id = create(root, 7);
        JsonNode first = run(id);
        assertThat(first.path("blobsCopied").asInt()).isEqualTo(1);
        assertThat(first.path("triggerMode").asText()).isEqualTo("MANUAL");
        Path snapshot = snapshot(root, first);
        JsonNode manifest = json.readTree(snapshot.resolve("manifest.json").toFile());
        Path dbFile = snapshot.resolve("db.sql.gz");
        assertThat(manifest.path("formatVersion").asInt()).isEqualTo(1);
        assertThat(manifest.path("snapshotId").asText()).isEqualTo(snapshot.getFileName().toString());
        assertThat(manifest.path("dbFile").asText()).isEqualTo("db.sql.gz");
        assertThat(manifest.path("dbBytes").asLong()).isEqualTo(Files.size(dbFile));
        assertThat(manifest.path("dbSha256").asText()).isEqualTo(Sha256.hex(Files.readAllBytes(dbFile)));
        assertThat(manifest.path("blobCount").asInt()).isEqualTo(1);
        assertThat(manifest.path("blobs").get(0).path("sha256").asText()).isEqualTo(hash);
        assertThat(manifest.path("blobs").get(0).path("sizeBytes").asLong()).isEqualTo(5);
        try (var sql = new GZIPInputStream(Files.newInputStream(dbFile))) {
            String dump = new String(sql.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(dump.contains(other.toString())).as("不可排除其它 schema 中的同名表数据").isTrue();
            assertThat(dump).contains("PostgreSQL database dump", "CREATE TABLE public.version_chunks", hash,
                    "CREATE TABLE public.gc_source")
                .doesNotContain("COPY public.gc_source ", binding.toString());
        }

        JsonNode second = run(id);
        assertThat(second.path("blobsCopied").asInt()).isZero();
        assertThat(second.path("blobsSkipped").asInt()).isEqualTo(second.path("blobsTotal").asInt());

        upload("first"); // 第二个版本引用同一个块。
        String next = upload("second");
        JsonNode third = run(id);
        assertThat(third.path("blobsTotal").asInt()).isEqualTo(2);
        assertThat(third.path("blobsCopied").asInt()).isEqualTo(1);
        assertThat(third.path("bytesCopied").asLong()).isEqualTo(6);
        assertThat(blob(root, next)).hasContent("second");
        assertThat(blob(root, hash)).hasContent("first");

        Files.writeString(blob(root, hash), "wrong");
        assertThat(run(id).path("blobsCopied").asInt()).isEqualTo(1);
        assertThat(blob(root, hash)).hasContent("first");
        JsonNode listed = read(perform(admin, get(TARGETS), null).andExpect(status().isOk()).andReturn()).get(0);
        assertThat(listed.path("lastRunAt").asText()).isNotEmpty();
        assertThat(listed.path("lastRun").path("status").asText()).isEqualTo("SUCCESS");
        unreference(hash, next);
    }

    @Test
    void rotationKeepsSharedBlobsAndStopsGcOnMalformedRetainedManifest() throws Exception {
        String old = upload("old-blob");
        String kept = upload("kept-blob");
        Path root = canonical(temp.resolve("target"));
        String id = create(root, 2);
        Path first = snapshot(root, run(id));
        unreference(old);
        Path second = snapshot(root, run(id));
        assertThat(blob(root, old)).exists();

        String orphan = Sha256.hex("untracked".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(blob(root, orphan).getParent());
        Files.writeString(blob(root, orphan), "untracked");
        // JSON 合法但缺少块清单时也必须停止 GC。
        Files.writeString(second.resolve("manifest.json"), "{}");
        JsonNode third = run(id);
        assertThat(third.path("prunedSnapshots").asInt()).isEqualTo(1);
        assertThat(first).doesNotExist();
        assertThat(second).exists();
        assertThat(blob(root, orphan)).exists();
        assertThat(blob(root, old)).exists();

        JsonNode fourth = run(id);
        assertThat(fourth.path("prunedSnapshots").asInt()).isEqualTo(1);
        assertThat(second).doesNotExist();
        assertThat(snapshot(root, third)).exists();
        assertThat(blob(root, orphan)).doesNotExist();
        assertThat(blob(root, old)).doesNotExist();
        assertThat(blob(root, kept)).hasContent("kept-blob");
        assertThat(blob(properties.dataDir(), old)).hasContent("old-blob");
        assertThat(blob(properties.dataDir(), kept)).hasContent("kept-blob");
        unreference(kept);
    }

    @Test
    void missingSourceBlobFailsEachAttemptAndDeduplicatesAlerts() throws Exception {
        String hash = upload("missing-blob");
        Path source = blob(properties.dataDir(), hash);
        Files.delete(source);
        Path root = canonical(temp.resolve("target"));
        String id = create(root, 1);
        try {
            UUID jobId = enqueue(id);
            jobs.runDue();
            assertThat(jobs.get(jobId).orElseThrow().getState()).isEqualTo(Job.FAILED);
            jdbc.update("update jobs set next_run_at = 'epoch' where id = ?", jobId);
            jobs.runDue();

            JsonNode runs = runs(id);
            assertThat(runs.size()).isEqualTo(2);
            assertThat(runs).allSatisfy(row -> {
                assertThat(row.path("status").asText()).isEqualTo("FAILED");
                assertThat(row.path("finishedAt").asText()).isNotEmpty();
                assertThat(row.path("error").asText()).contains(hash);
            });
            assertThat(root.resolve("snapshots")).isEmptyDirectory();
            assertThat(root.resolve(".tmp")).isEmptyDirectory();
            assertThat(jdbc.queryForObject("""
                select count(*) from notifications n join users u on u.id = n.user_id
                where u.username = 'admin' and n.category = 'OUTBOUND_BACKUP_FAILED' and n.dedupe_key = ?
                """, Integer.class, "outbound-failed:" + id)).isEqualTo(1);
            assertThat(jdbc.queryForList("select action from audit_events where resource_id = ?",
                String.class, id)).contains("OUTBOUND_BACKUP_TRIGGER");
            assertThat(jdbc.queryForObject("""
                select count(*) from audit_events where resource_id = ?
                    and action = 'OUTBOUND_BACKUP_FINISH' and detail ->> 'status' = 'FAILED'
                """, Integer.class, id)).isEqualTo(2);
        } finally {
            unreference(hash);
            lock.tryExclusive().orElseThrow().close();
        }
    }

    private String create(Path path, int retentionCount) throws Exception {
        return read(perform(admin, post(TARGETS), Map.of("name", path.getFileName().toString(),
            "path", path.toString(), "kind", "LOCAL_DIR", "retentionCount", retentionCount))
            .andExpect(status().isOk()).andReturn()).path("id").asText();
    }

    private String upload(String content) throws Exception {
        JsonNode directory = read(perform(admin, post("/api/v1/nodes"),
            Map.of("name", "outbound-" + UUID.randomUUID())).andExpect(status().isOk()).andReturn());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        String hash = Sha256.hex(bytes);
        String uploadId = read(perform(admin, post("/api/v1/uploads"), Map.of(
            "destParentId", directory.path("id").asText(), "filename", "probe", "size", bytes.length))
            .andExpect(status().isOk()).andReturn()).path("uploadId").asText();
        mvc.perform(request(admin, put("/api/v1/uploads/{id}/chunks/0", uploadId))
            .header("X-Sha256", hash).contentType(MediaType.APPLICATION_OCTET_STREAM).content(bytes))
            .andExpect(status().isNoContent());
        perform(admin, post("/api/v1/uploads/{id}/complete", uploadId), null).andExpect(status().isOk());
        return hash;
    }

    private void unreference(String... hashes) {
        for (String hash : hashes) {
            jdbc.update("delete from version_chunks where blob_hash = ?", hash);
        }
    }

    private UUID enqueue(String id) throws Exception {
        return UUID.fromString(read(perform(admin, post(TARGETS + "/" + id + "/run"), null)
            .andExpect(status().isAccepted()).andReturn()).path("jobId").asText());
    }

    private JsonNode run(String id) throws Exception {
        UUID jobId = enqueue(id);
        jobs.runDue();
        Job job = jobs.get(jobId).orElseThrow();
        assertThat(job.getState()).as(job.getError()).isEqualTo(Job.SUCCESS);
        return runs(id).get(0);
    }

    private JsonNode runs(String id) throws Exception {
        return read(perform(admin, get(TARGETS + "/" + id + "/runs?limit=50"), null)
            .andExpect(status().isOk()).andReturn());
    }

    private Auth login(String username, String password) throws Exception {
        var response = perform(null, post("/api/v1/auth/login"), Map.of("username", username, "password", password))
            .andExpect(status().isOk()).andReturn().getResponse();
        return new Auth(response.getHeader("Set-Cookie").split(";")[0], response.getHeader("X-CSRF-Token"));
    }

    private org.springframework.test.web.servlet.ResultActions perform(
        Auth auth, MockHttpServletRequestBuilder builder, Object body) throws Exception {
        request(auth, builder);
        if (body != null) builder.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        return mvc.perform(builder);
    }

    private MockHttpServletRequestBuilder request(Auth auth, MockHttpServletRequestBuilder builder) {
        if (auth != null) builder.header("Cookie", auth.cookie()).header("X-CSRF", auth.csrf());
        return builder;
    }

    private JsonNode read(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private static Path canonical(Path path) throws Exception {
        return path.getParent().toRealPath().resolve(path.getFileName());
    }

    private static Path snapshot(Path root, JsonNode run) {
        return root.resolve("snapshots").resolve(run.path("snapshotId").asText());
    }

    private static Path blob(Path root, String sha) {
        return root.resolve("blobs").resolve(sha.substring(0, 2)).resolve(sha);
    }

    private record Auth(String cookie, String csrf) {}
}
