package com.pnas.server.backup.scrub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.job.JobService;
import com.pnas.server.job.domain.Job;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "pnas.jobs.scheduler-enabled=false", "pnas.security.require-tls=false",
    "pnas.bootstrap.admin-username=admin", "pnas.bootstrap.admin-password=admin-secret"
})
@AutoConfigureMockMvc
@Testcontainers
class ScrubIntegrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("pnas.data-dir", () -> "build/test-data/scrub-" + System.nanoTime());
    }

    private static final String SCRUB = "/api/v1/backup/scrub";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JobService jobs;
    @Autowired BlobStore blobs;
    @Autowired ScrubService scrub;
    @Autowired PlatformTransactionManager transactionManager;

    private Auth admin;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("delete from version_chunks");
        jdbc.update("delete from jobs where type = 'backup.scrub'");
        jdbc.update("delete from scrub_runs");
        jdbc.update("delete from notifications where category = 'SCRUB_CORRUPTION'");
        admin = login("admin", "admin-secret");
    }

    @Test
    void rejectsNonAdminOnBothEndpoints() throws Exception {
        perform(admin, post("/api/v1/users"), Map.of(
            "username", "scrub-member", "displayName", "Member", "password", "member-secret"))
            .andExpect(status().isOk());
        Auth member = login("scrub-member", "member-secret");

        perform(member, post(SCRUB + "/run"), null).andExpect(status().isForbidden());
        perform(member, get(SCRUB + "/runs"), null).andExpect(status().isForbidden());
    }

    @Test
    void checksHealthyBlobsOnceAndRecordsBothAuditEventsWithoutAlert() throws Exception {
        String content = "healthy data";
        upload(content);
        upload(content);

        UUID jobId = enqueue();
        JsonNode run = run(jobId, Job.SUCCESS);
        assertThat(run.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(run.path("blobsChecked").asInt()).isEqualTo(1);
        assertThat(run.path("blobsMissing").asInt()).isZero();
        assertThat(run.path("blobsCorrupted").asInt()).isZero();
        assertThat(run.path("finishedAt").asText()).isNotBlank();
        assertThat(adminAlerts()).isZero();

        assertThat(jdbc.queryForObject("""
            select count(*) from audit_events where action = 'SCRUB_TRIGGER'
                and detail ->> 'jobId' = ? and actor_id = (select id from users where username = 'admin')
            """, Integer.class, jobId.toString())).isEqualTo(1);
        assertFinishAudit(run, "SUCCESS", 1, 0, 0);
    }

    @Test
    void recordsMissingAndCorruptedHashesAndNotifiesAdminsOnceDuringCooldown() throws Exception {
        String missing = upload("missing data");
        String corrupted = upload("original bytes");
        String changed = "modified bytes";
        Files.delete(blobs.blobPath(missing));
        Files.writeString(blobs.blobPath(corrupted), changed);

        JsonNode run = run(enqueue(), Job.SUCCESS);
        assertThat(run.path("status").asText()).isEqualTo("CORRUPTED");
        assertThat(run.path("blobsChecked").asInt()).isEqualTo(2);
        assertThat(run.path("blobsMissing").asInt()).isEqualTo(1);
        assertThat(run.path("blobsCorrupted").asInt()).isEqualTo(1);
        JsonNode detail = run.path("detail");
        assertThat(detail.path("missing").get(0).asText()).isEqualTo(missing);
        JsonNode sample = detail.path("corrupted").get(0);
        assertThat(sample.path("sha256").asText()).isEqualTo(corrupted);
        assertThat(sample.path("expectedSize").asLong()).isEqualTo(14);
        assertThat(sample.path("actualSize").asLong()).isEqualTo(14);
        assertThat(sample.path("actualSha256").asText()).isEqualTo(Sha256.hex(changed.getBytes(StandardCharsets.UTF_8)));
        assertThat(detail.path("truncated").asBoolean()).isFalse();
        assertFinishAudit(run, "CORRUPTED", 2, 1, 1);
        assertThat(adminAlerts()).isEqualTo(1);

        JsonNode next = run(enqueue(), Job.SUCCESS);
        assertThat(next.path("status").asText()).isEqualTo("CORRUPTED");
        assertThat(adminAlerts()).isEqualTo(1);
        var limited = perform(admin, get(SCRUB + "/runs").param("limit", "0"), null)
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1)).andReturn();
        assertThat(json.readTree(limited.getResponse().getContentAsByteArray()).get(0).path("id"))
            .isEqualTo(next.path("id"));
    }

    @Test
    void abortsOnReadFailureAndKeepsStoragePathOutOfErrors() throws Exception {
        String hash = upload("unreadable data");
        Files.delete(blobs.blobPath(hash));
        Files.createDirectory(blobs.blobPath(hash));

        UUID jobId = enqueue();
        JsonNode run = run(jobId, Job.FAILED);
        assertThat(run.path("status").asText()).isEqualTo("FAILED");
        assertThat(run.path("error").asText()).contains("读取").doesNotContain(blobs.blobPath(hash).toString());
        assertThat(jobs.get(jobId).orElseThrow().getError()).doesNotContain(blobs.blobPath(hash).toString());
        assertThat(run.path("blobsMissing").asInt()).isZero();
        assertThat(run.path("blobsCorrupted").asInt()).isZero();
        assertFinishAudit(run, "FAILED", 1, 0, 0);
        assertThat(adminAlerts()).isEqualTo(1);
    }

    @Test
    void checksAcrossPageBoundaryAndBoundsMissingSamples() throws Exception {
        String pivot = "0".repeat(61) + "1f4";
        upload("base version for pagination");
        jdbc.update("""
            insert into version_chunks (version_id, seq, blob_hash, size_bytes)
            select version_id, n + 1, lpad(to_hex(n), 64, '0'), 1
            from (select version_id from version_chunks limit 1) base cross join generate_series(1, 501) n
            """);
        jdbc.update("""
            insert into version_chunks (version_id, seq, blob_hash, size_bytes)
            select version_id, 503, blob_hash, 2 from version_chunks where blob_hash = ?
            """, pivot);

        JsonNode run = run(enqueue(), Job.SUCCESS);
        assertThat(run.path("blobsChecked").asInt()).isEqualTo(503);
        assertThat(run.path("blobsMissing").asInt()).isEqualTo(502);
        assertThat(run.path("detail").path("missing").size()).isEqualTo(50);
        assertThat(run.path("detail").path("truncated").asBoolean()).isTrue();
    }

    @Test
    void rejectsRepeatEnqueueWhileQueuedOrRunning() throws Exception {
        UUID jobId = enqueue();
        perform(admin, post(SCRUB + "/run"), null).andExpect(status().isConflict())
            .andExpect(jsonPath("$.message").value("已有完整性巡检任务正在排队或执行中"));
        jdbc.update("update jobs set state = 'RUNNING' where id = ?", jobId);
        perform(admin, post(SCRUB + "/run"), null).andExpect(status().isConflict());
    }

    @Test
    void concurrentManualRequestsOnlyEnqueueOneJob() throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> enqueueWhenReady(start));
            var second = executor.submit(() -> enqueueWhenReady(start));
            start.countDown();
            assertThat(new Integer[]{first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)})
                .containsExactlyInAnyOrder(202, 409);
        }
    }

    @Test
    void schedulesOnlyWhenDueAndNoActiveJobExists() {
        scrub.enqueueDue(Instant.now());
        scrub.enqueueDue(Instant.now());
        assertThat(scrubJobs()).isEqualTo(1);

        jobs.runDue();
        Instant latestStart = scrub.listRuns(1).getFirst().getStartedAt();
        scrub.enqueueDue(latestStart.plus(167, ChronoUnit.HOURS));
        assertThat(scrubJobs()).isEqualTo(1);
        scrub.enqueueDue(latestStart.plus(168, ChronoUnit.HOURS));
        assertThat(scrubJobs()).isEqualTo(2);
    }

    @Test
    void executionRequiresTheGlobalAdvisoryLockEvenWhenCalledOutsideTheQueue() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.queryForObject("select 1 from pg_advisory_xact_lock(hashtextextended('backup-scrub:global', 0))",
                Integer.class);
            assertThatThrownBy(scrub::execute).isInstanceOf(IllegalStateException.class)
                .hasMessage("已有完整性巡检正在执行");
        });
        assertThat(scrub.listRuns(1)).isEmpty();
        assertThat(scrub.execute().getStatus()).isEqualTo(ScrubRunStatus.SUCCESS);
    }

    private int scrubJobs() {
        return jdbc.queryForObject("select count(*) from jobs where type = 'backup.scrub'", Integer.class);
    }

    private int enqueueWhenReady(CountDownLatch start) throws Exception {
        start.await();
        return perform(admin, post(SCRUB + "/run"), null).andReturn().getResponse().getStatus();
    }

    private UUID enqueue() throws Exception {
        var result = perform(admin, post(SCRUB + "/run"), null).andExpect(status().isAccepted()).andReturn();
        return UUID.fromString(json.readTree(result.getResponse().getContentAsByteArray()).path("jobId").asText());
    }

    private JsonNode run(UUID jobId, String state) throws Exception {
        jobs.runDue();
        Job job = jobs.get(jobId).orElseThrow();
        assertThat(job.getState()).as(job.getError()).isEqualTo(state);
        var result = perform(admin, get(SCRUB + "/runs"), null).andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray()).get(0);
    }

    private void assertFinishAudit(JsonNode run, String state, int checked, int missing, int corrupted) {
        assertThat(jdbc.queryForObject("""
            select count(*) from audit_events where action = 'SCRUB_FINISH' and detail ->> 'runId' = ?
                and detail ->> 'status' = ? and (detail ->> 'blobsChecked')::int = ?
                and (detail ->> 'blobsMissing')::int = ? and (detail ->> 'blobsCorrupted')::int = ?
            """, Integer.class, run.path("id").asText(), state, checked, missing, corrupted)).isEqualTo(1);
    }

    private int adminAlerts() {
        return jdbc.queryForObject("""
            select count(*) from notifications n join users u on u.id = n.user_id
            where u.username = 'admin' and n.category = 'SCRUB_CORRUPTION' and n.level = 'CRITICAL'
                and n.dedupe_key = 'scrub-corruption'
            """, Integer.class);
    }

    private String upload(String content) throws Exception {
        var directory = perform(admin, post("/api/v1/nodes"), Map.of("name", "scrub-" + UUID.randomUUID()))
            .andExpect(status().isOk()).andReturn();
        String parentId = json.readTree(directory.getResponse().getContentAsByteArray()).path("id").asText();
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        String hash = Sha256.hex(bytes);
        var started = perform(admin, post("/api/v1/uploads"),
            Map.of("destParentId", parentId, "filename", "probe", "size", bytes.length))
            .andExpect(status().isOk()).andReturn();
        String id = json.readTree(started.getResponse().getContentAsByteArray()).path("uploadId").asText();
        mvc.perform(put("/api/v1/uploads/{id}/chunks/0", id).header("Cookie", admin.cookie())
                .header("X-CSRF", admin.csrf()).header("X-Sha256", hash)
                .contentType(MediaType.APPLICATION_OCTET_STREAM).content(bytes))
            .andExpect(status().isNoContent());
        perform(admin, post("/api/v1/uploads/{id}/complete", id), null).andExpect(status().isOk());
        return hash;
    }

    private Auth login(String username, String password) throws Exception {
        var response = perform(null, post("/api/v1/auth/login"), Map.of("username", username, "password", password))
            .andExpect(status().isOk()).andReturn().getResponse();
        return new Auth(response.getHeader("Set-Cookie").split(";")[0], response.getHeader("X-CSRF-Token"));
    }

    private ResultActions perform(Auth auth, MockHttpServletRequestBuilder request, Object body) throws Exception {
        if (auth != null) request.header("Cookie", auth.cookie()).header("X-CSRF", auth.csrf());
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        return mvc.perform(request);
    }

    private record Auth(String cookie, String csrf) {}
}
