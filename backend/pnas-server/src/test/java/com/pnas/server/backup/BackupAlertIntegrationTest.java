package com.pnas.server.backup;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.backup.domain.RunMode;
import com.pnas.server.backup.domain.RunStatus;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "pnas.backup.disk-low-threshold-bytes=100")
class BackupAlertIntegrationTest extends AbstractIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired BackupRunService runs;
    @Autowired PnasProperties properties;
    @Autowired DiskSpaceMonitor diskSpace;
    @MockBean DiskSpaceProbe probe;
    @TempDir Path temp;

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from notifications where category = 'DISK_SPACE_LOW'");
        jdbc.update("delete from outbound_backup_targets where name like 'backup-alert-%'");
        jdbc.update("delete from users where username like 'backup-alert-%'");
    }

    @Test
    void agentAlertsOnlyTheOwnerAndDedupesAcrossFailureStatesForSixHours() {
        UUID owner = createUser("MEMBER", "ACTIVE");
        UUID otherUser = createUser("MEMBER", "ACTIVE");
        var principal = new SessionPrincipal(owner, "owner", User.Role.MEMBER, null);
        UUID failedDevice = createDevice(owner, "Office NAS");
        UUID partialDevice = createDevice(owner, "Laptop");
        UUID healthyDevice = createDevice(owner, "Desktop");

        finish(principal, failedDevice, RunStatus.FAILED);
        finish(principal, failedDevice, RunStatus.PARTIAL);
        finish(principal, partialDevice, RunStatus.PARTIAL);
        finish(principal, healthyDevice, RunStatus.SUCCESS);

        assertThat(agentAlerts(failedDevice)).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("user_id", owner).containsEntry("level", "WARN");
            assertThat(row.get("title").toString()).contains("失败");
            assertThat(row.get("body").toString()).contains("Office NAS", "4", "2", "1", "读取失败");
        });
        assertThat(agentAlerts(partialDevice)).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("user_id", owner).containsEntry("level", "WARN");
            assertThat(row.get("title").toString()).contains("部分成功");
            assertThat(row.get("body").toString()).contains("Laptop");
        });
        assertThat(agentAlerts(healthyDevice)).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from notifications where user_id = ?", Integer.class,
            otherUser)).isZero();

        jdbc.update("update notifications set created_at = now() - interval '6 hours 1 minute' where dedupe_key = ?",
            "agent-backup-failed:" + failedDevice);
        finish(principal, failedDevice, RunStatus.FAILED);
        assertThat(agentAlerts(failedDevice)).hasSize(2);
    }

    @Test
    void diskAlertsDedupedNormalizedPathsAndOnlySendToActiveAdmins() throws Exception {
        UUID activeAdmin = createUser("ADMIN", "ACTIVE");
        UUID disabledAdmin = createUser("ADMIN", "DISABLED");
        UUID member = createUser("MEMBER", "ACTIVE");
        Path source = properties.dataDir().toAbsolutePath().normalize();
        Path target = temp.resolve("enabled");
        Path disabled = temp.resolve("disabled");
        Path unreadable = temp.resolve("unreadable");
        Path healthy = temp.resolve("healthy");
        createTarget(source.resolve("nested/.."), true);
        createTarget(target, true);
        createTarget(disabled, false);
        createTarget(unreadable, true);
        createTarget(healthy, true);
        when(probe.usableBytes(source)).thenReturn(0L);
        when(probe.usableBytes(target)).thenReturn(99L);
        when(probe.usableBytes(healthy)).thenReturn(100L);
        when(probe.usableBytes(unreadable)).thenThrow(new IOException("unavailable"));

        diskSpace.checkAll();
        diskSpace.checkAll();

        for (Path path : new Path[]{source, target}) {
            assertThat(jdbc.queryForList("""
                select user_id, level, body from notifications where category = 'DISK_SPACE_LOW' and dedupe_key = ?
                """, "disk-space-low:" + path)).filteredOn(row -> row.get("user_id").equals(activeAdmin))
                .singleElement().satisfies(row -> {
                    assertThat(row).containsEntry("level", "WARN");
                    assertThat(row.get("body").toString()).contains(path.toString(), "100");
                });
        }
        assertThat(jdbc.queryForList("""
            select dedupe_key from notifications where user_id = ? and category = 'DISK_SPACE_LOW'
            """, String.class, activeAdmin)).containsExactlyInAnyOrder(
                "disk-space-low:" + source, "disk-space-low:" + target);
        assertThat(jdbc.queryForObject("""
            select count(*) from notifications where user_id in (?, ?) and category = 'DISK_SPACE_LOW'
            """, Integer.class, disabledAdmin, member)).isZero();
        verify(probe, times(2)).usableBytes(source);
        verify(probe, never()).usableBytes(disabled);
    }

    @Test
    void fileStoreProbeFindsTheNearestExistingAncestor() throws IOException {
        assertThat(new FileStoreDiskSpaceProbe().usableBytes(temp.resolve("missing/nested"))).isNotNegative();
    }

    private void finish(SessionPrincipal principal, UUID deviceId, RunStatus status) {
        var run = runs.start(principal, deviceId, RunMode.MANUAL);
        int filesFailed = status == RunStatus.SUCCESS ? 0 : 1;
        runs.finish(principal, run.getId(), new BackupRunService.Finish(status, 4, 2, 1, filesFailed, 64,
            filesFailed == 0 ? null : "读取失败"));
    }

    private UUID createUser(String role, String status) {
        String name = "backup-alert-" + UUID.randomUUID();
        return jdbc.queryForObject("""
            insert into users (username, display_name, password_hash, role, status)
            values (?, ?, 'unused', ?, ?) returning id
            """, UUID.class, name, name, role, status);
    }

    private UUID createDevice(UUID owner, String name) {
        return jdbc.queryForObject("""
            insert into devices (id, user_id, name, platform, pat_hash)
            values (gen_random_uuid(), ?, ?, 'MAC', ?) returning id
            """, UUID.class, owner, name, UUID.randomUUID().toString());
    }

    private void createTarget(Path path, boolean enabled) {
        jdbc.update("insert into outbound_backup_targets (name, path, enabled) values (?, ?, ?)",
            "backup-alert-" + UUID.randomUUID(), path.toString(), enabled);
    }

    private List<Map<String, Object>> agentAlerts(UUID deviceId) {
        return jdbc.queryForList("""
            select user_id, level, title, body from notifications where category = 'AGENT_BACKUP_FAILED' and dedupe_key = ?
            """, "agent-backup-failed:" + deviceId);
    }
}
