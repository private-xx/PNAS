package com.pnas.server.blobstore;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.audit.AuditService;
import com.pnas.server.blobstore.GcInventory.ObjectKey;
import com.pnas.server.blobstore.GcInventory.PhysicalObject;
import com.pnas.server.common.MutationLock;
import com.pnas.server.files.StoragePolicyService;
import com.pnas.server.files.UploadSessionRepository;
import com.pnas.server.job.JobHandler;
import com.pnas.server.job.JobRepository;
import com.pnas.server.job.MaintenanceExecution;
import com.pnas.server.job.domain.Job;
import com.pnas.server.stream.TranscodeAssetRepository;
import com.pnas.server.stream.TranscodeService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class StorageGcHandler implements JobHandler {
    public static final String TYPE = "storage.gc";
    private static final int LIMIT = 100;
    private final JobRepository jobs;
    private final MaintenanceExecution execution;
    private final GcInventory inventory;
    private final GcCandidates candidates;
    private final MaintenanceLock maintenance;
    private final MutationLock tree;
    private final TranscodeAssetRepository assets;
    private final StoragePolicyService policies;
    private final UploadSessionRepository uploads;
    private final PlatformTransactionManager transactions;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuditService audit;
    private final Clock clock;

    @Override public String type() { return TYPE; }

    private static final class Counts {
        final Map<String, Integer> reasons = new HashMap<>();
        int scanned, protectedCount, candidates, failed;
        long candidateBytes, deleted, deletedBytes, cancelled;

        void skip(String reason) { reasons.merge(reason, 1, Integer::sum); }

        Counts copy() {
            var next = new Counts();
            next.reasons.putAll(reasons);
            next.scanned = scanned;
            next.protectedCount = protectedCount;
            next.candidates = candidates;
            next.candidateBytes = candidateBytes;
            next.deleted = deleted;
            next.deletedBytes = deletedBytes;
            next.cancelled = cancelled;
            next.failed = failed;
            return next;
        }
    }

    private static final class Progress {
        final UUID scan = UUID.randomUUID();
        final Job job;
        final boolean preview;
        final UUID actor;
        final Map<String, Object> previous;
        Counts committed = new Counts();

        Progress(Job job) {
            this.job = job;
            previous = job.getResult() == null ? Map.of() : job.getResult();
            var payload = job.getPayload();
            preview = !Boolean.FALSE.equals(payload.get("dryRun"));
            actor = payload.containsKey("actorId") ? UUID.fromString(payload.get("actorId").toString()) : null;
        }

        private long total(String key, long delta) {
            return Math.addExact(((Number) previous.getOrDefault(key, 0)).longValue(), delta);
        }

        // 扫描及候选描述本次快照，只有实际副作用跨尝试累计。不能从文件缺失倒推回滚批次。
        Map<String, Object> result(Counts c) {
            var result = new HashMap<String, Object>();
            result.put("dryRun", preview);
            result.put("scanned", c.scanned);
            result.put("protected", c.protectedCount);
            result.put("candidates", c.candidates);
            result.put("candidateBytes", c.candidateBytes);
            result.put("failed", c.failed);
            result.put("skipReasons", Map.copyOf(c.reasons));
            result.put("deleted", total("deleted", c.deleted));
            result.put("deletedBytes", total("deletedBytes", c.deletedBytes));
            result.put("cancelledUploads", total("cancelledUploads", c.cancelled));
            result.put("attemptDelta", Map.of("deleted", c.deleted, "deletedBytes", c.deletedBytes,
                "cancelledUploads", c.cancelled));
            return result;
        }
    }

    @Override
    public Map<String, Object> run(Job job) {
        Progress progress = new Progress(job);
        try {
            if (job.getPayload().containsKey("retentionDays")) throw new IllegalArgumentException("物理回收不接受保留期");
            if (!progress.preview && !policies.get().gcEnabled()) throw new Deferred("DISABLED");
            validateSource();
            candidates.verifyOpenReferences();
            if (!progress.preview) cancelIdle(progress);
            // 先完成全量目录及引用检查，再分页读取本轮命中的到期证据，目录异常不能留下半轮授权。
            var page = new ArrayList<PhysicalObject>(LIMIT);
            try (var stream = inventory.scan()) {
                stream.forEachOrdered(object -> {
                    page.add(object);
                    if (page.size() == LIMIT) {
                        batch(progress, (counts, lease) -> observe(progress, counts, page));
                        page.clear();
                    }
                });
            }
            if (!page.isEmpty()) batch(progress, (counts, lease) -> observe(progress, counts, page));
            while (batch(progress, (counts, lease) -> candidates.forgetUnseen(progress.scan, LIMIT)) == LIMIT) {
                // 清除消失或无法确认的旧证据，每批重新让出排他锁。
            }
            if (!progress.preview) {
                while (batch(progress, (counts, lease) -> collect(progress, counts, lease)) == LIMIT) {
                    // 下一批必须重新取锁和打开事务。
                }
            }
        } catch (Deferred deferred) {
            progress.committed.skip(deferred.getMessage());
        } catch (IOException | RuntimeException failure) {
            // 无法证实扫描完整性：废弃旧证据，重试从首次无引用重新计时。
            candidates.invalidateEpoch();
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                execution.require(job);
                recordFailure(progress, failure instanceof IOException || failure instanceof UncheckedIOException
                    ? "SOURCE_FAILED" : "CHECK_FAILED");
            });
            throw new IllegalStateException("物理回收检查失败", failure);
        }
        var result = progress.result(progress.committed);
        execution.summary(job, progress.actor, "STORAGE_GC", result);
        return result;
    }

    private void recordFailure(Progress p, String reason) {
        // 提交可能成功但回执丢失。锁行更新在未决事务之后生效，只在本次尚无新进度时用初始结果。
        // 否则保留库内整份批次（含累计量及本次增量），只追加失败信息，审计使用同一份结果。
        p.committed.failed++;
        p.committed.skip(reason);
        try {
            String stored = jdbc.queryForObject("""
                update jobs set result = case when result is null or result=?::jsonb then ?::jsonb
                    else result || jsonb_build_object('failed', 1,
                        'skipReasons', (result->'skipReasons') || jsonb_build_object(?::text, 1)) end
                where id=? and state='RUNNING' and attempt=? returning result::text
                """, String.class, json.writeValueAsString(p.previous), json.writeValueAsString(p.result(p.committed)),
                reason, p.job.getId(), p.job.getAttempt());
            audit.record(p.actor, "STORAGE_GC", "JOB", p.job.getId().toString(),
                json.readValue(stored, new TypeReference<>() {}));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void validateSource() throws IOException {
        Path root = inventory.sourceRoot();
        for (String target : jdbc.queryForList("select path from outbound_backup_targets", String.class)) {
            Path backup = Path.of(target);
            if (!backup.isAbsolute() || !backup.equals(backup.normalize())
                    || root.startsWith(backup) || backup.startsWith(root)) {
                throw new IOException("源数据与备份目录不独立");
            }
        }
        inventory.verifySource();
    }

    private static class Deferred extends RuntimeException {
        Deferred(String reason) { super(reason); }
    }

    @FunctionalInterface
    private interface Batch { int execute(Counts counts, MaintenanceLock.Lease lease) throws IOException; }

    private int batch(Progress p, Batch work) {
        try (var lease = maintenance.tryExclusive().orElseThrow(() -> new Deferred("BUSY"))) {
            var tx = new TransactionTemplate(transactions);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            var pending = p.committed.copy();
            int processed = tx.execute(status -> {
                tree.acquire();
                execution.require(p.job);
                if (!p.preview && !policies.get().gcEnabled()) throw new Deferred("DISABLED");
                try {
                    validateSource();
                    verifyLeases(p, lease);
                    int count = work.execute(pending, lease);
                    var result = p.result(pending);
                    int changed = jdbc.update("""
                        update jobs set result=?::jsonb where id=? and state='RUNNING' and attempt=?
                        """, json.writeValueAsString(result), p.job.getId(), p.job.getAttempt());
                    if (changed != 1) throw new IllegalStateException("维护任务已失效");
                    audit.record(p.actor, "STORAGE_GC_BATCH", "JOB", p.job.getId().toString(), result);
                    return count;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            p.committed = pending;
            return processed;
        }
    }

    private void cancelIdle(Progress p) {
        var cutoff = clock.instant().minus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
        for (;;) {
            var page = uploads.idle(cutoff, LIMIT);
            if (page.isEmpty()) return;
            batch(p, (counts, lease) -> {
                uploads.lockIdleDestinations(page);
                for (var id : page) {
                    var session = uploads.findByIdForUpdate(id).orElse(null);
                    if (session == null || !"OPEN".equals(session.getState())
                            || session.getLastActivityAt().isAfter(cutoff)) continue;
                    verifyLeases(p, lease);
                    session.setState("CANCELLED");
                    counts.cancelled++;
                    audit.record(p.actor, "UPLOAD_EXPIRE", "UPLOAD", id.toString(), Map.of());
                }
                return page.size();
            });
            if (page.size() < LIMIT) return;
        }
    }

    private void lockPublication(ObjectKey key) {
        if (key.kind().equals("HLS")) assets.lock(TranscodeService.publicationLock(key.sha()));
    }

    private int observe(Progress p, Counts counts, List<PhysicalObject> page) throws IOException {
        for (var file : page) {
            counts.scanned++;
            var key = file.key();
            lockPublication(key);
            boolean referenced = candidates.referenced(key);
            if (referenced || !file.equals(inventory.current(key))) {
                candidates.invalidate(key);
                counts.protectedCount++;
                counts.skip(referenced ? "REFERENCED" : "CHANGED");
                continue;
            }
            if (!candidates.observe(file, p.scan, clock.instant())) counts.skip("GRACE");
            counts.candidates++;
            counts.candidateBytes += file.bytes();
        }
        return page.size();
    }

    private void verifyLeases(Progress p, MaintenanceLock.Lease lease) {
        int sourcePid = lease.verifyExclusive();
        if (!jobs.holdsMaintenanceJob(p.job.getId(), p.job.getAttempt(), p.job.getMaintenancePid(), sourcePid)) {
            throw new IllegalStateException("维护任务已失锁");
        }
    }

    private int collect(Progress p, Counts counts, MaintenanceLock.Lease lease) throws IOException {
        var due = candidates.due(p.scan, clock.instant(), LIMIT);
        if (due.isEmpty()) return 0;
        candidates.verifyOpenReferences();
        var confirmed = new ArrayList<PhysicalObject>();
        for (var evidence : due) {
            var key = evidence.key();
            lockPublication(key);
            if (candidates.referenced(key)) {
                candidates.invalidate(key);
                counts.skip("REFERENCED");
                continue;
            }
            var file = inventory.current(key);
            if (!evidence.matches(file)) {
                candidates.invalidate(key);
                counts.skip("CHANGED");
                continue;
            }
            confirmed.add(file);
        }
        for (var file : confirmed) {
            if (inventory.delete(file, () -> verifyLeases(p, lease))) {
                counts.deleted++;
                counts.deletedBytes += file.bytes();
            } else counts.skip("CHANGED");
            candidates.invalidate(file.key());
        }
        return due.size();
    }
}
