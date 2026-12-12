package com.pnas.server;

import com.pnas.server.common.PnasProperties;
import com.pnas.server.job.JobService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** 每个执行 GC 的测试类独享 JUnit 临时根、Testcontainers schema；错配时连预览也不运行。 */
public abstract class GcTestSupport {
    @TempDir protected static Path temp;
    @MockBean protected Clock clock;
    @Autowired private PnasProperties storage;
    @Autowired private JdbcTemplate db;
    @Autowired private JobService queue;
    protected static final Instant START = Instant.parse("2026-12-12T00:00:00.123456Z");

    @DynamicPropertySource
    static void isolated(DynamicPropertyRegistry registry) throws IOException {
        AbstractIntegrationTest.props(registry);
        Path dir = temp.toRealPath();
        registry.add("pnas.data-dir", dir::toString);
    }

    @BeforeEach
    void checkIsolation() throws IOException {
        assertThat(storage.dataDir()).isEqualTo(temp.toRealPath());
        assertThat(db.queryForObject("select current_schema()", String.class)).isEqualTo(schema());
        when(clock.instant()).thenReturn(START);
    }

    protected static int drainDueJobs(JobService jobs) {
        return AbstractIntegrationTest.drainDueJobs(jobs);
    }

    protected abstract String schema();

    protected void enableGc() {
        db.update("""
            insert into app_settings(key,value) values ('storage.policy','{"retentionDays":30,"gcEnabled":true}')
            on conflict(key) do update set value=excluded.value
            """);
    }

    protected Map<String, Object> gc(boolean preview) {
        var id = queue.enqueue("storage.gc", Map.of("dryRun", preview));
        queue.forceRun(id);
        var job = queue.get(id).orElseThrow();
        assertThat(job.getState()).as(job.getError()).isEqualTo("SUCCESS");
        assertThat(job.getResult()).containsEntry("dryRun", preview).containsEntry("failed", 0);
        return job.getResult();
    }
}
