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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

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
        if (db.queryForList("select * from gc_source").isEmpty()) bindTestSource(storage.dataDir());
        when(clock.instant()).thenReturn(START);
    }

    /** 只由测试在已确认的专用临时根下离线登记，应用启动绝不创建标识。 */
    public static Map<String, Object> marker(Path root) throws IOException {
        var sourceId = UUID.randomUUID();
        Path marker = Files.createFile(root.resolve(".pnas-source-" + sourceId));
        return Map.of("source_id", sourceId, "device", Files.getAttribute(root, "unix:dev"),
            "root_inode", Files.getAttribute(root, "unix:ino"), "marker_inode", Files.getAttribute(marker, "unix:ino"),
            "blobs_inode", Files.getAttribute(root.resolve("blobs"), "unix:ino"),
            "derived_inode", Files.getAttribute(root.resolve("derived"), "unix:ino"),
            "thumbs_inode", Files.getAttribute(root.resolve("derived/thumbs"), "unix:ino"));
    }

    protected void bindTestSource(Path root) throws IOException {
        assertThat(root.toRealPath().startsWith(temp.toRealPath())).isTrue();
        var b = marker(root);
        db.update("""
            insert into gc_source(source_id,device,root_inode,marker_inode,blobs_inode,derived_inode,thumbs_inode)
            values (?,?,?,?,?,?,?)
            """, b.get("source_id"), b.get("device"), b.get("root_inode"), b.get("marker_inode"),
            b.get("blobs_inode"), b.get("derived_inode"), b.get("thumbs_inode"));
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
