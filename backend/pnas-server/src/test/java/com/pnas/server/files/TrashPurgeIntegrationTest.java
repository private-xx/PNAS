package com.pnas.server.files;

import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.MutationLock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static java.time.temporal.ChronoUnit.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TrashPurgeIntegrationTest extends TrashTestBase {
    @Autowired UploadService uploads;
    @Autowired BlobStore blobs;
    @Autowired MutationLock lock;
    @Autowired TransactionTemplate transactions;

    @Test
    void staleTrashBatchIsRejected() throws Exception {
        UUID id = trash(dir(home), DUE);
        String batch = body(as(owner, get("/api/v1/nodes?trash=true"))).at("/0/trashedAt").asText();
        assertThat(batch).isEqualTo(DUE.toString());
        as(owner, delete(PERMANENT, id).param("trashedAt", batch.replace("123456", "123"))).andExpect(status().isConflict());
        as(owner, delete(PERMANENT, id)).andExpect(status().isBadRequest());
        mvc.perform(delete(PERMANENT, id).param("trashedAt", batch).header("Authorization", bearer()))
            .andExpect(status().isForbidden());
        var stranger = login(members.createMember("other-" + UUID.randomUUID(), "乙", "secret123"), "secret123");
        as(stranger, delete(PERMANENT, id).param("trashedAt", batch)).andExpect(status().isForbidden());
        files.restore(owner.me(), id);
        as(owner, delete(PERMANENT, id).param("trashedAt", batch)).andExpect(status().isConflict());
        files.trash(owner.me(), id);
        as(owner, delete(PERMANENT, id).param("trashedAt", batch)).andExpect(status().isConflict());
        String current = body(as(owner, get("/api/v1/nodes?trash=true"))).at("/0/trashedAt").asText();
        as(owner, delete(PERMANENT, id).param("trashedAt", current)).andExpect(status().isNoContent());
        as(admin, delete(PERMANENT, id).param("trashedAt", current)).andExpect(status().isNotFound());
        as(admin, delete(PERMANENT, trash(dir(home), DUE)).param("trashedAt", batch)).andExpect(status().isNoContent());
        assertThat(jdbc.queryForList("select action from audit_events where resource_id=? and actor_id=?",
            String.class, id.toString(), owner.id())).contains("NODE_TRASH", "NODE_RESTORE", "NODE_PURGE");
    }

    @Test
    void expiryRechecksEachTree() throws Exception {
        UUID due = trash(dir(home), DUE);
        UUID young = trash(dir(home), DUE.plus(1, MICROS));
        UUID nested = dir(home);
        UUID independent = trash(dir(nested), DUE.plus(1, MICROS));
        trash(nested, DUE);
        UUID busy = dir(home);
        UUID dest = dir(busy);
        UUID open = uploads.start(owner.user(), dest, "私密文件", 1);
        trash(dest, DUE);
        trash(busy, DUE);
        UUID mixed = dir(home);
        UUID child = trash(dir(mixed), DUE);
        jdbc.update("update nodes set owner_id=? where id=?", admin.id(), child);
        trash(mixed, DUE);
        UUID bound = dir(home);
        UUID library = trash(dir(bound), DUE);
        jdbc.update("insert into libraries(name,root_node_id,type) values (?,?,'PHOTO')", library.toString(), library);
        trash(bound, DUE);
        UUID backup = jdbc.queryForObject("""
            insert into nodes(parent_id,owner_id,kind,name) values (?,?,'DIR','自动备份') returning id
            """, UUID.class, home, owner.id());
        trash(backup, DUE);
        for (UUID protectedId : List.of(busy, mixed, bound, backup, dest)) {
            as(admin, delete(PERMANENT, protectedId).param("trashedAt", DUE.toString())).andExpect(status().isConflict());
        }
        policy(30, true, false).andExpect(status().isOk());
        UUID job = enqueue(DELETE);
        policy(31, true, false).andExpect(status().isOk());
        assertThat(run(job).get("deleted").intValue()).isZero();
        policy(30, true, false).andExpect(status().isOk());
        // 成功的任务不可重新领取；下一次扫描需按当前策略另行入队。
        var result = run(enqueue(DELETE));
        assertThat(result.get("scanned").intValue()).isEqualTo(7);
        assertThat(result.get("deleted").intValue()).isOne();
        assertThat(result.get("protected").intValue()).isEqualTo(6);
        for (String reason : List.of("NOT_EXPIRED", "NESTED_NOT_EXPIRED", "OPEN_UPLOAD", "MIXED_OWNER", "LIBRARY_ROOT", "PROTECTED_PATH")) {
            assertThat(result.at("/skipReasons/" + reason).intValue()).as(result.toString()).isOne();
        }
        assertThat(result.toString()).doesNotContain("私密文件", busy.toString());
        assertThat(nodes.existsById(due)).isFalse();
        for (UUID retained : List.of(young, nested, independent, busy, dest, mixed, child, bound, library, backup)) {
            assertThat(nodes.existsById(retained)).isTrue();
        }
        assertThat(jdbc.queryForObject("select state from upload_sessions where id=?", String.class, open)).isEqualTo("OPEN");
        assertThat(run(enqueue(DELETE)).get("deleted").intValue()).isZero();
    }

    @Test
    void backupDeviceAndMixedAncestorAreProtectedButOrdinaryNamesAreNot() throws Exception {
        UUID device = UUID.randomUUID();
        jdbc.update("insert into devices(id,user_id,name,platform,pat_hash) values (?,?,'电脑','MAC',?)",
            device, owner.id(), device.toString());
        UUID backup = jdbc.queryForObject("""
            insert into nodes(parent_id,owner_id,kind,name) values (?,?,'DIR','自动备份') returning id
            """, UUID.class, home, owner.id());
        UUID deviceRoot = jdbc.queryForObject("""
            insert into nodes(parent_id,owner_id,kind,name) values (?,?,'DIR',?) returning id
            """, UUID.class, backup, owner.id(), device.toString());
        UUID boundary = dir(home);
        UUID below = dir(boundary);
        jdbc.update("update nodes set owner_id=? where id=?", admin.id(), boundary);
        for (UUID id : List.of(deviceRoot, below)) {
            trash(id, DUE);
            as(admin, delete(PERMANENT, id).param("trashedAt", DUE.toString())).andExpect(status().isConflict());
        }
        UUID ordinary = files.createDir(owner.me(), dir(home), "自动备份").id();
        UUID youngChild = trash(dir(ordinary), NOW);
        trash(ordinary, DUE);
        as(owner, delete(PERMANENT, ordinary).param("trashedAt", DUE.toString())).andExpect(status().isNoContent());
        assertThat(nodes.existsById(youngChild)).isFalse();
        policy(30, true, false).andExpect(status().isOk());
        var result = run(enqueue(DELETE));
        assertThat(result.at("/skipReasons/PROTECTED_PATH").intValue()).isOne();
        assertThat(result.at("/skipReasons/MIXED_OWNER").intValue()).isOne();
        assertThat(nodes.findAllById(List.of(deviceRoot, below))).hasSize(2);
    }

    @Test
    void deletesAllMetadataFromLeavesButNeverBlobs() throws Exception {
        UUID root = dir(home), nested = dir(root), leaf = dir(nested);
        byte[] data = {7, 8, 9};
        String sha = Sha256.hex(data);
        UUID session = uploads.start(owner.user(), leaf, "照片", data.length);
        uploads.acceptChunk(owner.id(), session, 0, new ByteArrayInputStream(data), sha);
        UUID file = uploads.complete(owner.id(), session).nodeId();
        UUID cancelled = uploads.start(owner.user(), root, "未完成", 1);
        uploads.cancel(owner.id(), cancelled);
        UUID version = jdbc.queryForObject("select id from file_versions where node_id=?", UUID.class, file);
        jdbc.update("insert into acl_entries(node_id,principal_type,principal_id,perms) values (?,'USER',?,'r')", nested, admin.id());
        jdbc.update("insert into playback_progress(user_id,node_id) values (?,?)", owner.id(), file);
        jdbc.update("insert into stream_tickets(token_hash,user_id,node_id,expires_at) values (?,?,?,now())", sha, owner.id(), file);
        jdbc.update("insert into transcode_assets(file_version_id,node_id,version_sha,status) values (?,?,?,'READY')", version, file, sha);
        jdbc.update("""
            insert into media_assets(id,file_version_id,node_id,kind,taken_at,taken_at_source,thumb_status,indexed_at)
                values (gen_random_uuid(),?,?,'PHOTO',now(),'EXIF','READY',now())
            """, version, file);
        UUID lib = jdbc.queryForObject("insert into libraries(name,root_node_id,type) values (?,?,'PHOTO') returning id",
            UUID.class, file.toString(), home);
        jdbc.update("insert into library_items(library_id,node_id,title,manual_override) values (?,?,'手填',true)", lib, file);
        trash(nested, DUE);
        trash(root, DUE);
        policy(30, true, false).andExpect(status().isOk());
        assertThat(run(enqueue(DELETE)).get("deleted").intValue()).isOne();
        var orphanRoots = jdbc.queryForList("select id from nodes where owner_id=? and parent_id is null and id<>?", UUID.class, owner.id(), home);
        assertThat(orphanRoots).isEmpty();
        assertThat(nodes.findAllById(List.of(root, nested, leaf, file))).isEmpty();
        for (String table : List.of("acl_entries", "file_versions", "library_items", "media_assets", "transcode_assets", "playback_progress", "stream_tickets")) {
            assertThat(jdbc.queryForList("select node_id from " + table + " where node_id in (?,?)", nested, file)).isEmpty();
        }
        assertThat(jdbc.queryForList("select id from version_chunks where version_id=?", version)).isEmpty();
        assertThat(jdbc.queryForList("select id from upload_sessions where id in (?,?)", session, cancelled)).isEmpty();
        assertThat(jdbc.queryForList("select id from libraries where id=?", lib)).hasSize(1);
        assertThat(blobs.blobPath(sha)).hasBinaryContent(data);
    }

    @Test
    void restoreWinsWhileExpiryWaitsForTreeLock() throws Exception {
        UUID id = trash(dir(home), DUE);
        policy(30, true, false).andExpect(status().isOk());
        UUID job = enqueue(DELETE);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var restore = pool.submit(() -> transactions.executeWithoutResult(tx -> {
                lock.acquire();
                files.restore(owner.me(), id);
                entered.countDown();
                try {
                    assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) { throw new AssertionError(e); }
            }));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var expiry = pool.submit(() -> run(job));
            try {
                org.awaitility.Awaitility.await().until(() -> jdbc.queryForObject(
                    "select exists(select 1 from pg_locks where locktype='advisory' and not granted)", Boolean.class));
            } finally { release.countDown(); }
            restore.get();
            assertThat(expiry.get().at("/skipReasons/STALE_BATCH").intValue()).isOne();
            assertThat(nodes.findById(id).orElseThrow().getTrashedAt()).isNull();
        }
    }

    @Test
    void failedTreeRollsBackAndRetryOnlyCountsRemainingWork() throws Exception {
        UUID root = dir(home), child = dir(root);
        UUID session = uploads.start(owner.user(), child, "终态", 1);
        uploads.cancel(owner.id(), session);
        trash(root, DUE.minus(1, MICROS));
        UUID good = trash(dir(home), DUE);
        policy(30, true, false).andExpect(status().isOk());
        UUID job = enqueue(DELETE);
        // 仅在测试 schema 阻止根的删除，验证已删除的子项与会话一并回滚。
        jdbc.execute("create table purge_guard(node_id uuid references nodes(id))");
        try {
            jdbc.update("insert into purge_guard values (?)", root);
            var result = run(job);
            assertThat(result.get("failed").intValue()).isOne();
            assertThat(result.get("deleted").intValue()).isOne();
            assertThat(result.toString()).doesNotContain("purge_guard", root.toString());
            assertThat(nodes.existsById(good)).isFalse();
            assertThat(nodes.findAllById(List.of(root, child))).hasSize(2);
            assertThat(jdbc.queryForList("select id from upload_sessions where id=?", session)).hasSize(1);
        } finally {
            jdbc.execute("drop table purge_guard");
        }
        var retry = run(enqueue(DELETE));
        assertThat(retry.get("failed").intValue()).isZero();
        assertThat(retry.get("deleted").intValue()).isOne();
        assertThat(nodes.existsById(root)).isFalse();
        assertThat(run(enqueue(DELETE)).get("deleted").intValue()).isZero();
    }

    @Test
    void switchIsReadAgainAfterEachTreeCommits() throws Exception {
        trash(dir(home), DUE);
        trash(dir(home), DUE);
        policy(30, true, false).andExpect(status().isOk());
        // 让第一棵树的提交同时切换开关；后续树不可复用任务启动时的策略。
        jdbc.execute("""
            create function disable_expiry() returns trigger language plpgsql as $$
            begin
                update app_settings set value=jsonb_set(value,'{trashEnabled}','false') where key='storage.policy';
                return old;
            end $$;
            create trigger disable_expiry after delete on nodes for each row execute function disable_expiry();
            """);
        try {
            var result = run(enqueue(DELETE));
            assertThat(result.get("deleted").intValue()).isOne();
            assertThat(result.at("/skipReasons/DISABLED").intValue()).isOne();
        } finally {
            jdbc.execute("drop trigger disable_expiry on nodes; drop function disable_expiry()");
        }
    }
}
