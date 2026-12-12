package com.pnas.server.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.MutationLock;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.iam.domain.User;
import com.pnas.server.job.JobRepository;
import com.pnas.server.job.JobService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static java.time.temporal.ChronoUnit.DAYS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 在 Testcontainers 内另建 schema，过期扫描看不到其他套件的回收项。 */
@SpringBootTest(properties = {"spring.flyway.default-schema=trash_tests", "spring.datasource.hikari.schema=trash_tests"})
@AutoConfigureMockMvc
abstract class TrashTestBase extends AbstractIntegrationTest {
    static final String POLICY = "/api/v1/admin/storage/policy";
    static final String MAINTAIN = "/api/v1/admin/storage/maintenance";
    static final String PERMANENT = "/api/v1/nodes/{id}/permanent";
    static final String DELETE = "{\"type\":\"TRASH\",\"dryRun\":false}";
    static final Instant NOW = Instant.parse("2026-12-12T00:00:00.123456Z");
    static final Instant DUE = NOW.minus(30, DAYS);
    @MockBean Clock clock;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired UserService members;
    @Autowired FilesService files;
    @Autowired JobService jobs;
    @Autowired NodeRepository nodes;
    Actor admin, owner;
    UUID home;

    record Actor(User user, String cookie, String csrf) {
        UUID id() { return user.getId(); }
        SessionPrincipal me() { return new SessionPrincipal(id(), user.getUsername(), user.getRole(), UUID.randomUUID()); }
    }

    @BeforeEach
    void setup() throws Exception {
        assertThat(jdbc.queryForObject("select current_schema()", String.class)).isEqualTo("trash_tests");
        when(clock.instant()).thenReturn(NOW);
        admin = login(users.findByUsername("admin").orElseThrow(), "admin-secret");
        owner = login(members.createMember("trash-" + UUID.randomUUID(), "甲", "secret123"), "secret123");
        home = files.homeOf(owner.me()).getId();
    }

    @AfterEach
    void resetFixture() {
        jdbc.update("delete from trash_tests.app_settings where key='storage.policy'");
        jdbc.update("delete from trash_tests.jobs where type in ('trash.expire','storage.gc')");
        jdbc.update("update trash_tests.nodes set trashed_at=null where trashed_at is not null");
    }

    Actor login(User user, String password) throws Exception {
        var res = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", user.getUsername(), "password", password))))
            .andExpect(status().isOk()).andReturn().getResponse();
        return new Actor(user, res.getHeader("Set-Cookie").split(";")[0], res.getHeader("X-CSRF-Token"));
    }

    ResultActions as(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Cookie", actor.cookie()).header("X-CSRF", actor.csrf())
            .contentType(MediaType.APPLICATION_JSON));
    }

    JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    String bearer() throws Exception {
        return "Bearer " + body(as(admin, post("/api/v1/devices").content("{\"name\":\"电脑\",\"platform\":\"MAC\"}")))
            .get("token").asText();
    }

    UUID dir(UUID parent) { return files.createDir(owner.me(), parent, UUID.randomUUID().toString()).id(); }

    UUID trash(UUID id, Instant at) {
        jdbc.update("update nodes set trashed_at=? where id=?", Timestamp.from(at), id);
        return id;
    }

    String policyTag() throws Exception {
        return as(admin, get(POLICY)).andExpect(status().isOk()).andExpect(header().exists("ETag"))
            .andReturn().getResponse().getHeader("ETag");
    }

    ResultActions policy(int days, boolean enabled, boolean gc) throws Exception {
        return as(admin, put(POLICY).header("If-Match", policyTag()).content(json.writeValueAsBytes(Map.of(
            "retentionDays", days, "trashEnabled", enabled, "gcEnabled", gc))));
    }

    UUID enqueue(String request) throws Exception {
        return UUID.fromString(body(as(admin, post(MAINTAIN).content(request))).get("jobId").asText());
    }

    JsonNode run(UUID id) {
        jobs.forceRun(id);
        var job = jobs.get(id).orElseThrow();
        assertThat(job.getState()).as(job.getError()).isEqualTo("SUCCESS");
        return json.valueToTree(job.getResult());
    }
}

class StoragePolicyIntegrationTest extends TrashTestBase {
    @Autowired TransactionTemplate transactions;
    @Autowired MutationLock lock;
    @Autowired JobRepository queue;
    @Autowired StorageScheduler scheduler;
    @Autowired ApplicationContext context;

    @Test
    void cannotRestoreAnotherAdminsDisabledSwitch() throws Exception {
        policy(30, true, true).andExpect(status().isOk());
        String stale = policyTag();
        String current = policy(30, false, true).andExpect(status().isOk()).andReturn().getResponse().getHeader("ETag");
        assertThat(current).isNotEqualTo(stale).isEqualTo(policyTag());
        String change = "{\"retentionDays\":30,\"trashEnabled\":true,\"gcEnabled\":false}";
        for (String value : List.of(stale, "*", "W/" + current)) {
            as(admin, put(POLICY).header("If-Match", value).content(change)).andExpect(status().isPreconditionFailed());
        }
        as(admin, put(POLICY).content(change)).andExpect(status().isPreconditionFailed());
        assertThat(body(as(admin, get(POLICY))).get("trashEnabled").booleanValue()).isFalse();
        assertThat(policyTag()).isEqualTo(current);
    }

    @Test
    void policyIsPreviewFirst() throws Exception {
        as(admin, get(POLICY)).andExpect(status().isOk()).andExpect(content().json(
            "{\"retentionDays\":30,\"trashEnabled\":false,\"gcEnabled\":false}", true));
        UUID old = trash(dir(home), NOW.minus(5, DAYS));
        for (int days : List.of(0, 3651)) {
            policy(days, true, false).andExpect(status().isBadRequest());
            as(admin, post(MAINTAIN).content("{\"type\":\"TRASH\",\"retentionDays\":" + days + "}"))
                .andExpect(status().isBadRequest());
        }
        for (String invalid : List.of("{}", "{\"type\":\"GC\",\"retentionDays\":1}",
                "{\"type\":\"TRASH\",\"dryRun\":false,\"retentionDays\":1}", "{\"type\":\"TRASH\",\"dryRun\":0}")) {
            as(admin, post(MAINTAIN).content(invalid)).andExpect(status().isBadRequest());
        }
        as(admin, post(MAINTAIN).content(DELETE)).andExpect(status().isConflict());
        var estimate = run(enqueue("{\"type\":\"TRASH\",\"retentionDays\":1}"));
        assertThat(estimate.get("dryRun").booleanValue()).isTrue();
        assertThat(estimate.get("candidates").intValue()).isOne();
        for (String field : List.of("deleted", "failed", "candidateBytes", "deletedBytes", "protected")) {
            assertThat(estimate.get(field).intValue()).isZero();
        }
        assertThat(nodes.existsById(old)).isTrue();
        assertThat(body(as(admin, get(POLICY))).get("retentionDays").intValue()).isEqualTo(30);
        String realGc = "{\"type\":\"GC\",\"dryRun\":false}";
        as(admin, post(MAINTAIN).content(realGc)).andExpect(status().isConflict());
        UUID preview = enqueue("{\"type\":\"GC\"}");
        assertThat(jobs.get(preview).orElseThrow().getPayload()).containsEntry("dryRun", true);
        policy(3650, false, true).andExpect(status().isOk());
        UUID real = enqueue(realGc);
        assertThat(real).isNotEqualTo(preview).isEqualTo(enqueue(realGc));
        as(admin, post("/api/v1/jobs/{id}/cancel", real)).andExpect(status().isOk());
        policy(3650, false, false).andExpect(status().isOk());
        as(admin, post("/api/v1/jobs/{id}/retry", real)).andExpect(status().isConflict());
        policy(1, true, false).andExpect(status().isOk());
        assertThat(run(enqueue("{\"type\":\"TRASH\"}")).get("deleted").intValue()).isZero();
        UUID pending = enqueue(DELETE);
        policy(1, false, false).andExpect(status().isOk());
        assertThat(run(pending).at("/skipReasons/DISABLED").intValue()).isOne();
        assertThat(nodes.existsById(old)).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from audit_events where resource_id=? and actor_id=?",
            Integer.class, pending.toString(), admin.id())).isGreaterThanOrEqualTo(2);
    }

    @Test
    void maintenanceRequiresInteractiveAdminIncludingJobControls() throws Exception {
        String pat = bearer();
        for (var request : List.of(get(POLICY), put(POLICY), post(MAINTAIN))) {
            as(owner, request.content("{}")).andExpect(status().isForbidden());
        }
        for (var request : List.of(get(POLICY), put(POLICY), post(MAINTAIN))) {
            mvc.perform(request.header("Authorization", pat).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        }
        mvc.perform(post(MAINTAIN).header("Cookie", admin.cookie()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"type\":\"TRASH\"}")).andExpect(status().isForbidden());
        for (String type : List.of("trash.expire", "storage.gc")) {
            UUID id = jdbc.queryForObject("insert into jobs(type,state) values (?,'FAILED') returning id", UUID.class, type);
            for (String op : List.of("cancel", "retry")) {
                mvc.perform(post("/api/v1/jobs/{id}/" + op, id).header("Authorization", pat))
                    .andExpect(status().isForbidden());
            }
            if (type.equals("storage.gc")) {
                as(admin, post("/api/v1/jobs/{id}/retry", id)).andExpect(status().isOk());
            }
        }
    }

    @Test
    void dailyDispatchPreviewsByDefaultAndDeduplicatesActiveWork() throws Exception {
        assertThat(context.getBeansOfType(StorageScheduler.Daily.class)).isEmpty();
        UUID due = trash(dir(home), DUE);
        scheduler.daily();
        scheduler.daily();
        assertThat(jdbc.queryForList("select id from jobs where type='storage.gc' and payload->>'dryRun'='true'"))
            .hasSize(1);
        var queued = jdbc.queryForList("select id from jobs where type='trash.expire'", UUID.class);
        assertThat(queued).hasSize(1);
        assertThat(run(queued.getFirst()).get("dryRun").booleanValue()).isTrue();
        policy(30, true, false).andExpect(status().isOk());
        assertThat(run(jobs.enqueue("trash.expire", Map.of())).get("dryRun").booleanValue()).isTrue();
        assertThat(nodes.existsById(due)).isTrue();
        scheduler.daily();
        UUID real = jdbc.queryForObject("select id from jobs where type='trash.expire' and state='QUEUED'", UUID.class);
        for (String state : List.of("RUNNING", "FAILED")) {
            jdbc.update("update jobs set state=? where id=?", state, real);
            scheduler.daily();
            assertThat(jdbc.queryForList("select id from jobs where type='trash.expire' and state<>'SUCCESS'"))
                .hasSize(1);
        }
        assertThat(run(real).get("deleted").intValue()).isOne();
        assertThat(jdbc.queryForList("select id from audit_events where resource_id=? and actor_id is null and action='NODE_PURGE'",
            due.toString())).hasSize(1);
    }

    @Test
    void retryCannotBypassSwitchOrQueueDuplicate() throws Exception {
        policy(30, true, false).andExpect(status().isOk());
        UUID old = enqueue(DELETE);
        as(admin, post("/api/v1/jobs/{id}/cancel", old)).andExpect(status().isOk());
        policy(30, false, false).andExpect(status().isOk());
        as(admin, post("/api/v1/jobs/{id}/retry", old)).andExpect(status().isConflict());
        policy(30, true, false).andExpect(status().isOk());
        UUID next = enqueue(DELETE);
        as(admin, post("/api/v1/jobs/{id}/retry", old)).andExpect(status().isConflict());
        assertThat(jobs.get(old).orElseThrow().getState()).isEqualTo("DEAD");
        run(next);
        as(admin, post("/api/v1/jobs/{id}/retry", old)).andExpect(status().isOk());
    }

    @ParameterizedTest
    @CsvSource({"retry,RUNNING", "retry,SUCCESS", "cancel,RUNNING", "cancel,SUCCESS"})
    void controlsCannotOverwriteConcurrentClaimOrCompletion(String operation, String finalState) throws Exception {
        UUID id = jdbc.queryForObject("""
            insert into jobs(type,state,attempt,next_run_at) values ('trash.expire','FAILED',1,now()-interval '1 day')
            returning id
            """, UUID.class);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var response = transactions.execute(tx -> {
                // 重试会在树锁前读任务；取消不需要树锁，直接让它等待领取事务的行锁。
                if (operation.equals("retry")) lock.acquire();
                assertThat(queue.claimDue(id, 1, Instant.now())).isOne();
                var request = pool.submit(() -> as(admin, post("/api/v1/jobs/{id}/" + operation, id)));
                // 用真实阻塞关系作屏障：确认独立的 HTTP 事务已经等到本事务，才允许领取提交。
                await().pollInSameThread().until(() -> jdbc.queryForObject("""
                    select exists(select 1 from pg_locks where not granted
                        and pg_backend_pid() = any(pg_blocking_pids(pid)) and locktype=?)
                    """, Boolean.class, operation.equals("retry") ? "advisory" : "transactionid"));
                if (finalState.equals("SUCCESS")) {
                    jdbc.update("update jobs set state='SUCCESS', finished_at=now(), result='{}' where id=?", id);
                }
                return request;
            });
            response.get(10, TimeUnit.SECONDS).andExpect(status().isConflict());
        }
        var job = jobs.get(id).orElseThrow();
        assertThat(job.getState()).isEqualTo(finalState);
        assertThat(job.getAttempt()).isEqualTo(2);
        assertThat(job.getStartedAt()).isNotNull();
        assertThat(job.getError()).isNull();
        if (finalState.equals("SUCCESS")) {
            assertThat(job.getFinishedAt()).isNotNull();
            assertThat(job.getResult()).isEmpty();
        }
        assertThat(jdbc.queryForList("select id from audit_events where resource_id=? and action in ('JOB_CANCEL','JOB_RETRY')",
            id.toString())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"trash.expire", "storage.gc"})
    void runningMaintenanceCannotBeCancelledOrRequeued(String type) throws Exception {
        UUID id = jdbc.queryForObject("insert into jobs(type,state) values (?,'RUNNING') returning id", UUID.class, type);
        as(admin, post("/api/v1/jobs/{id}/cancel", id)).andExpect(status().isConflict());
        as(admin, post("/api/v1/jobs/{id}/retry", id)).andExpect(status().isConflict());
        assertThat(jobs.get(id).orElseThrow().getState()).isEqualTo("RUNNING");
    }

    @Test
    void ordinaryRunningJobKeepsExistingControls() throws Exception {
        UUID id = jdbc.queryForObject("insert into jobs(type,state) values ('ordinary','RUNNING') returning id", UUID.class);
        try {
            as(admin, post("/api/v1/jobs/{id}/cancel", id)).andExpect(status().isOk());
            assertThat(jobs.get(id).orElseThrow().getState()).isEqualTo("DEAD");
            as(admin, post("/api/v1/jobs/{id}/retry", id)).andExpect(status().isOk());
            assertThat(jobs.get(id).orElseThrow().getState()).isEqualTo("QUEUED");
        } finally {
            jdbc.update("delete from jobs where id=?", id);
        }
    }

    @Test
    void concurrentEquivalentRequestsShareOneQueuedJob() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<UUID> request = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return enqueue("{\"type\":\"TRASH\"}");
            };
            var requests = pool.invokeAll(List.of(request, request));
            UUID first = requests.getFirst().get();
            assertThat(requests.getLast().get()).isEqualTo(first);
            assertThat(enqueue("{\"type\":\"TRASH\",\"retentionDays\":1}")).isNotEqualTo(first);
        }
    }
}
