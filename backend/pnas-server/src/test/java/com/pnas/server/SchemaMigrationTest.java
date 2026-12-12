package com.pnas.server;

import java.util.List;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaMigrationTest extends AbstractIntegrationTest {

    @Autowired JdbcTemplate jdbc;

    @Test
    void gcUpgradesV13WithoutInheritingEvidence() {
        var flyway = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("gc_upgrade");
        flyway.target("13").load().migrate();
        flyway.target("14").load().migrate();
        assertThat(columnsOf("gc_candidates")).contains("kind", "sha", "variant", "first_seen", "identity", "bytes",
            "first_scan", "last_scan", "epoch");
        for (String schema : List.of("public", "gc_upgrade")) {
            var indexes = jdbc.queryForList("select indexdef from pg_indexes where schemaname=?", String.class, schema);
            assertThat(indexes).anyMatch(i -> i.contains("gc_candidates USING btree (kind, sha, variant)"));
            assertThat(indexes).anyMatch(i -> i.contains("upload_sessions USING gin") && i.contains("chunk_hashes"));
            assertThat(indexes).anyMatch(i -> i.contains("upload_sessions USING btree (last_activity_at"));
        }
        assertThat(jdbc.queryForList("select * from gc_upgrade.gc_candidates")).isEmpty();
        assertThatThrownBy(() -> jdbc.update("""
            insert into gc_upgrade.gc_candidates(kind,sha,variant,first_seen,identity,bytes,first_scan,last_scan,epoch)
            values ('THUMB',repeat('a',64),'128',now(),repeat('b',64),1,gen_random_uuid(),gen_random_uuid(),gen_random_uuid())
            """)).isInstanceOf(DataAccessException.class);
    }

    @Test
    void sourceUpgradeRequiresExplicitBindingAndRetiresOldEvidence() {
        var flyway = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("gc_binding_upgrade");
        flyway.target("14").load().migrate();
        jdbc.update("""
            insert into gc_binding_upgrade.app_settings(key,value) values
                ('storage.policy', '{"retentionDays":90,"gcEnabled":true,"trashEnabled":true}')
            """);
        String epoch = "select epoch from gc_binding_upgrade.gc_epoch";
        UUID old = jdbc.queryForObject(epoch, UUID.class);
        flyway.target("15").load().migrate();
        assertThat(jdbc.queryForList("select * from gc_binding_upgrade.gc_source")).isEmpty();
        assertThat(jdbc.queryForList("select * from public.gc_source")).isEmpty();
        assertThat(jdbc.queryForObject(epoch, UUID.class)).isNotEqualTo(old);
        assertThat(jdbc.queryForObject("""
            select value->>'gcEnabled' from gc_binding_upgrade.app_settings where key='storage.policy'
            """, String.class)).isEqualTo("false");
    }

    @Test
    void expiryUpgradeIndexesOldTrashWithoutEnablingDeletion() {
        var flyway = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("expiry_upgrade");
        flyway.target("12").load().migrate();
        jdbc.update("""
            with u as (insert into expiry_upgrade.users(username,password_hash,role)
                values ('owner','unused','MEMBER') returning id)
            insert into expiry_upgrade.nodes(owner_id,name,kind,trashed_at) select id,'旧项','DIR',now()-interval '90 days' from u
            """);
        flyway.target("13").load().migrate();
        for (String schema : List.of("expiry_upgrade", "public")) {
            var indexes = jdbc.queryForList("select indexdef from pg_indexes where schemaname=?", String.class, schema);
            assertThat(indexes).anyMatch(i -> i.contains("nodes USING btree (trashed_at, id)"));
            assertThat(indexes).anyMatch(i -> i.contains("upload_sessions USING btree (dest_parent_id, state)"));
        }
        assertThat(jdbc.queryForList("select id from expiry_upgrade.nodes where trashed_at is not null")).hasSize(1);
        assertThat(jdbc.queryForList("select id from expiry_upgrade.jobs")).isEmpty();
        assertThat(jdbc.queryForList("select key from expiry_upgrade.app_settings where key='storage.policy' "
            + "and (value->>'trashEnabled'='true' or value->>'gcEnabled'='true')")).isEmpty();
    }

    @Test
    void shareLookupUpgradesV10WithoutChangingExistingRules() {
        // 仅在 Testcontainers 的独立 schema 回放升级，不接触其他测试的表。
        var flyway = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("share_upgrade");
        flyway.target("10").load().migrate();
        UUID id = jdbc.queryForObject("""
            with owner as (
                insert into share_upgrade.users(username,password_hash,role) values ('owner','unused','MEMBER') returning id
            ), home as (
                insert into share_upgrade.nodes(owner_id,kind,name) select id,'DIR','home' from owner returning id,owner_id
            )
            insert into share_upgrade.acl_entries(node_id,principal_type,principal_id,perms,inherited)
            select id,'USER',owner_id,'w',false from home returning id
            """, UUID.class);
        flyway.target("11").load().migrate();
        for (String schema : List.of("public", "share_upgrade")) {
            assertThat(jdbc.queryForList("""
                select indexdef from pg_indexes where schemaname = ? and tablename = 'acl_entries'
                """, String.class, schema)).anyMatch(index -> index.endsWith("(principal_type, principal_id, node_id)"));
        }
        assertThat(jdbc.queryForObject("""
            select perms from share_upgrade.acl_entries where id = ? and not inherited
            """, String.class, id)).isEqualTo("w");
    }

    @Test
    void uploadResultsUpgradeDoesNotGuessHistoryOrExpireOldOpenSessions() {
        var flyway = Flyway.configure().dataSource(jdbc.getDataSource()).schemas("upload_upgrade");
        flyway.target("11").load().migrate();
        jdbc.update("""
            with owner as (
                insert into upload_upgrade.users(username,password_hash,role) values ('owner','unused','MEMBER') returning id
            ), home as (
                insert into upload_upgrade.nodes(owner_id,kind,name) select id,'DIR','home' from owner returning id,owner_id
            )
            insert into upload_upgrade.upload_sessions(user_id,dest_parent_id,filename,total_size,chunk_size,state,created_at)
            select owner_id,id,'old',0,4194304,state,'2000-01-01' from home cross join (values ('OPEN'),('COMPLETE')) s(state)
            """);
        var before = jdbc.queryForObject("select now()", java.sql.Timestamp.class);
        flyway.target("12").load().migrate();
        assertThat(jdbc.queryForList("""
            select state from upload_upgrade.upload_sessions where last_activity_at between ? and now()
              and completed_node_id is null and completed_version_id is null and completed_dedup is null
            """, String.class, before)).containsExactlyInAnyOrder("OPEN", "COMPLETE");
        assertThat(jdbc.queryForList("""
            select column_name || ':' || udt_name || ':' || is_nullable from information_schema.columns
            where table_schema='public' and table_name='upload_sessions'
            """, String.class)).contains("completed_node_id:uuid:YES", "completed_version_id:uuid:YES",
                "completed_dedup:bool:YES", "last_activity_at:timestamptz:NO");
    }

    @Test
    void flywayMigratesAllCoreTables() {
        Integer n = jdbc.queryForObject("""
            select count(*) from information_schema.tables
            where table_schema='public' and table_name in
            ('users','groups','group_members','nodes','acl_entries',
             'file_versions','version_chunks','upload_sessions','http_sessions','jobs')
            """, Integer.class);
        assertThat(n).isEqualTo(10);
    }

    @Test
    void securityAndSettingsMigrationAddsColumnsAndPartialIndexes() {
        assertThat(jdbc.queryForList("""
            select column_name from information_schema.columns
            where table_schema = 'public' and table_name = 'login_attempts'
            """, String.class)).containsExactlyInAnyOrder(
                "scope", "key", "failures", "lock_level", "locked_until", "updated_at");
        assertThat(jdbc.queryForList("""
            select column_name from information_schema.columns
            where table_schema = 'public' and table_name = 'http_sessions'
            """, String.class)).contains("client_ip", "user_agent", "last_seen_at");
        assertThat(jdbc.queryForList("""
            select column_name from information_schema.columns
            where table_schema = 'public' and table_name = 'app_settings'
            """, String.class)).containsExactlyInAnyOrder("key", "value", "updated_by", "updated_at");
        assertThat(jdbc.queryForList("""
            select indexdef from pg_indexes where schemaname = 'public'
            and indexname in ('ix_login_attempts_locked', 'ix_http_sessions_user_active')
            """, String.class)).hasSize(2)
            .anySatisfy(index -> assertThat(index)
                .contains("ix_login_attempts_locked", "(locked_until)", "WHERE (locked_until IS NOT NULL)"))
            .anySatisfy(index -> assertThat(index)
                .contains("ix_http_sessions_user_active", "(user_id, created_at DESC)", "WHERE (revoked_at IS NULL)"));
    }

    @Test
    void mediaAssetsTableHasExpectedColumns() {
        var columns = jdbc.queryForList(
            "select column_name from information_schema.columns where table_name = 'media_assets'",
            String.class);
        assertThat(columns).contains("id", "file_version_id", "node_id", "kind", "taken_at",
            "taken_at_source", "width", "height", "gps_lat", "gps_lon", "duration_ms",
            "thumb_status", "indexed_at");
    }

    @Test
    void backupTablesExistWithExpectedColumns() {
        var devices = jdbc.queryForList(
            "select column_name from information_schema.columns where table_name = 'devices' and table_schema = 'public'",
            String.class);
        assertThat(devices).contains("id", "user_id", "name", "platform", "pat_hash",
            "created_at", "last_seen_at", "revoked_at");
        var runs = jdbc.queryForList(
            "select column_name from information_schema.columns where table_name = 'backup_runs' and table_schema = 'public'",
            String.class);
        assertThat(runs).contains("id", "device_id", "user_id", "mode", "status", "started_at",
            "finished_at", "files_seen", "files_uploaded", "files_skipped", "files_failed",
            "bytes_uploaded", "error");
        var fv = jdbc.queryForList(
            "select column_name from information_schema.columns where table_name = 'file_versions' and table_schema = 'public'",
            String.class);
        assertThat(fv).contains("source_mtime");
        var sessions = jdbc.queryForList(
            "select column_name from information_schema.columns where table_name = 'upload_sessions' and table_schema = 'public'",
            String.class);
        assertThat(sessions).contains("source_mtime");
    }

    @Test
    void performanceIndexesExist() {
        var indexes = jdbc.queryForList("""
            select indexname from pg_indexes
            where schemaname = 'public' and (
                (tablename = 'file_versions' and indexname = 'ix_file_versions_manifest_sha')
                or (tablename = 'nodes' and indexname = 'ix_nodes_parent_active')
                or (tablename = 'version_chunks' and indexname = 'ix_version_chunks_blob_hash_size')
            )
            """, String.class);
        assertThat(indexes).containsExactlyInAnyOrder(
            "ix_file_versions_manifest_sha", "ix_nodes_parent_active", "ix_version_chunks_blob_hash_size");
    }

    @Test
    void auditEventsHasExpectedColumnsAndIndexes() {
        var columns = jdbc.queryForList("""
            select column_name from information_schema.columns
            where table_schema = 'public' and table_name = 'audit_events'
            """, String.class);
        assertThat(columns).containsExactlyInAnyOrder(
            "id", "at", "actor_id", "action", "resource_type", "resource_id", "ip", "detail");

        var indexes = jdbc.queryForList("""
            select indexdef from pg_indexes
            where schemaname = 'public' and tablename = 'audit_events'
            """, String.class);
        assertThat(indexes).anyMatch(i -> i.contains("ix_audit_events_at")
            && i.endsWith("(at DESC, id DESC)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_audit_events_actor_at")
            && i.endsWith("(actor_id, at DESC, id DESC)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_audit_events_action_at")
            && i.endsWith("(action, at DESC, id DESC)"));
    }

    @Test
    void outboundBackupScrubAndNotificationsHaveExpectedColumnsAndIndexes() {
        assertThat(columnsOf("outbound_backup_targets")).containsExactlyInAnyOrder(
            "id", "name", "kind", "path", "retention_count", "interval_hours", "enabled",
            "last_run_at", "created_at", "updated_at");
        assertThat(columnsOf("outbound_backup_runs")).containsExactlyInAnyOrder(
            "id", "target_id", "trigger_mode", "status", "snapshot_id", "started_at", "finished_at",
            "db_bytes", "blobs_total", "blobs_copied", "blobs_skipped", "bytes_copied",
            "pruned_snapshots", "error");
        assertThat(columnsOf("scrub_runs")).containsExactlyInAnyOrder(
            "id", "status", "started_at", "finished_at", "blobs_checked", "blobs_missing",
            "blobs_corrupted", "detail", "error");
        assertThat(columnsOf("notifications")).containsExactlyInAnyOrder(
            "id", "user_id", "level", "category", "title", "body", "dedupe_key", "read_at", "created_at");

        var indexes = jdbc.queryForList("""
            select indexdef from pg_indexes where schemaname = 'public'
            and tablename in ('outbound_backup_runs', 'scrub_runs', 'notifications')
            """, String.class);
        assertThat(indexes).anyMatch(i -> i.contains("ix_outbound_runs_target_started")
            && i.endsWith("(target_id, started_at DESC)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_scrub_runs_started")
            && i.endsWith("(started_at DESC)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_notifications_user_created")
            && i.endsWith("(user_id, created_at DESC, id DESC)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_notifications_user_unread")
            && i.endsWith("(user_id, created_at DESC, id DESC) WHERE (read_at IS NULL)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_notifications_dedupe")
            && i.endsWith("(user_id, dedupe_key, created_at DESC) WHERE (dedupe_key IS NOT NULL)"));
    }

    @Test
    void streamingTablesHaveExpectedColumnsAndIndexes() {
        assertThat(columnsOf("libraries")).containsExactlyInAnyOrder(
            "id", "name", "root_node_id", "type", "options", "created_by", "created_at", "updated_at");
        assertThat(columnsOf("library_items")).containsExactlyInAnyOrder(
            "id", "library_id", "node_id", "title", "release_year", "season_no", "episode_no",
            "overview", "poster_sha", "meta", "manual_override", "created_at", "updated_at");
        assertThat(columnsOf("transcode_assets")).containsExactlyInAnyOrder(
            "id", "file_version_id", "node_id", "version_sha", "status", "video_codec", "audio_codec",
            "width", "height", "duration_ms", "profiles", "error", "created_at", "updated_at");
        assertThat(columnsOf("playback_progress")).containsExactlyInAnyOrder(
            "user_id", "node_id", "position_sec", "duration_sec", "completed", "updated_at");
        assertThat(columnsOf("stream_tickets")).containsExactlyInAnyOrder(
            "id", "token_hash", "user_id", "node_id", "expires_at", "created_at");

        var indexes = jdbc.queryForList("""
            select indexdef from pg_indexes where schemaname = 'public'
            and tablename in ('library_items', 'transcode_assets', 'playback_progress', 'stream_tickets')
            """, String.class);
        assertThat(indexes).anyMatch(i -> i.contains("ix_library_items_lib_title")
            && i.endsWith("(library_id, title, id)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_library_items_node") && i.endsWith("(node_id)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_transcode_assets_node") && i.endsWith("(node_id)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_transcode_assets_sha") && i.endsWith("(version_sha)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_playback_progress_user_updated")
            && i.endsWith("(user_id, updated_at DESC)"));
        assertThat(indexes).anyMatch(i -> i.contains("ix_stream_tickets_expires") && i.endsWith("(expires_at)"));
    }

    private List<String> columnsOf(String table) {
        return jdbc.queryForList("""
            select column_name from information_schema.columns
            where table_schema = 'public' and table_name = ?
            """, String.class, table);
    }

    @Test
    void auditEventsRejectsUpdatesAndDeletes() {
        UUID id = jdbc.queryForObject("""
            insert into audit_events (action, resource_type) values ('MIGRATION_TEST', 'TEST')
            returning id
            """, UUID.class);

        assertThatThrownBy(() -> jdbc.update("update audit_events set detail = '{}' where id = ?", id))
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("audit_events is append-only");
        assertThatThrownBy(() -> jdbc.update("delete from audit_events where id = ?", id))
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("audit_events is append-only");
    }
}
