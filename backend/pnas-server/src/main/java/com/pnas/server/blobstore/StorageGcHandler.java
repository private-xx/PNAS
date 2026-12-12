package com.pnas.server.blobstore;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.audit.AuditService;
import com.pnas.server.blobstore.GcInventory.ObjectKey;
import com.pnas.server.blobstore.GcInventory.PhysicalObject;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.files.StoragePolicyService;
import com.pnas.server.files.UploadSessionRepository;
import com.pnas.server.job.JobHandler;
import com.pnas.server.job.JobRepository;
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
    private final PnasProperties properties;
    private final Clock clock;

    @Override public String type() { return TYPE; }

    private static final class Progress {
        final UUID scan = UUID.randomUUID();
        final Job job;
        final boolean preview;
        final UUID actor;
        final Map<String, Integer> reasons = new HashMap<>();
        int scanned, protectedCount, candidates, deleted, failed, cancelled;
        long candidateBytes, deletedBytes;

        Progress(Job job) {
            this.job = job;
            var payload = job.getPayload();
            preview = !Boolean.FALSE.equals(payload.get("dryRun"));
            actor = payload.containsKey("actorId") ? UUID.fromString(payload.get("actorId").toString()) : null;
        }

        void skip(String reason) { reasons.merge(reason, 1, Integer::sum); }

        Map<String, Object> result() {
            return Map.of("dryRun", preview, "scanned", scanned, "protected", protectedCount, "candidates", candidates,
                "deleted", deleted, "failed", failed, "candidateBytes", candidateBytes, "deletedBytes", deletedBytes,
                "skipReasons", Map.copyOf(reasons), "cancelledUploads", cancelled);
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
                        batch(progress, lease -> observe(progress, page));
                        page.clear();
                    }
                });
            }
            if (!page.isEmpty()) batch(progress, lease -> observe(progress, page));
            while (batch(progress, lease -> candidates.forgetUnseen(progress.scan, LIMIT)) == LIMIT) {
                // 清除消失或无法确认的旧证据，每批重新让出排他锁。
            }
            if (!progress.preview) {
                while (batch(progress, lease -> collect(progress, lease)) == LIMIT) {
                    // 下一批必须重新取锁和打开事务。
                }
            }
        } catch (Deferred deferred) {
            progress.skip(deferred.getMessage());
        } catch (IOException | RuntimeException failure) {
            progress.failed++;
            progress.skip(failure instanceof IOException || failure instanceof UncheckedIOException
                ? "SOURCE_FAILED" : "CHECK_FAILED");
            job.setResult(progress.result());
            // 无法证实扫描完整性：废弃旧证据，重试从首次无引用重新计时。
            candidates.invalidateEpoch();
            audit.record(progress.actor, "STORAGE_GC", "JOB", job.getId().toString(), progress.result());
            throw new IllegalStateException("物理回收检查失败", failure);
        }
        var result = progress.result();
        audit.record(progress.actor, "STORAGE_GC", "JOB", job.getId().toString(), result);
        return result;
    }

    private void validateSource() throws IOException {
        Path root = properties.dataDir().toAbsolutePath().normalize();
        for (String target : jdbc.queryForList("select path from outbound_backup_targets", String.class)) {
            Path backup = Path.of(target).normalize();
            if (!backup.isAbsolute() || root.startsWith(backup) || backup.startsWith(root)) {
                throw new IOException("源数据与备份目录不独立");
            }
        }
        inventory.verifySource();
    }

    private static class Deferred extends RuntimeException {
        Deferred(String reason) { super(reason); }
    }

    @FunctionalInterface
    private interface Batch { int execute(MaintenanceLock.Lease lease) throws IOException; }

    private int batch(Progress p, Batch work) {
        try (var lease = maintenance.tryExclusive().orElseThrow(() -> new Deferred("BUSY"))) {
            var tx = new TransactionTemplate(transactions);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            return tx.execute(status -> {
                tree.acquire();
                if (!p.preview && !policies.get().gcEnabled()) throw new Deferred("DISABLED");
                try {
                    validateSource();
                    verifyLeases(p, lease);
                    int count = work.execute(lease);
                    var result = p.result();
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
        }
    }

    private void cancelIdle(Progress p) {
        var cutoff = clock.instant().minus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
        for (;;) {
            var page = uploads.idle(cutoff, LIMIT);
            if (page.isEmpty()) return;
            batch(p, lease -> {
                uploads.lockIdleDestinations(page);
                for (var id : page) {
                    var session = uploads.findByIdForUpdate(id).orElse(null);
                    if (session == null || !"OPEN".equals(session.getState())
                            || session.getLastActivityAt().isAfter(cutoff)) continue;
                    verifyLeases(p, lease);
                    session.setState("CANCELLED");
                    p.cancelled++;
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

    private int observe(Progress p, List<PhysicalObject> page) throws IOException {
        for (var file : page) {
            p.scanned++;
            var key = file.key();
            lockPublication(key);
            boolean referenced = candidates.referenced(key);
            if (referenced || !file.equals(inventory.current(key))) {
                candidates.invalidate(key);
                p.protectedCount++;
                p.skip(referenced ? "REFERENCED" : "CHANGED");
                continue;
            }
            if (!candidates.observe(file, p.scan, clock.instant())) p.skip("GRACE");
            p.candidates++;
            p.candidateBytes += file.bytes();
        }
        return page.size();
    }

    private void verifyLeases(Progress p, MaintenanceLock.Lease lease) {
        if (!jobs.holdsMaintenanceJob(p.job.getId(), p.job.getAttempt())) {
            throw new IllegalStateException("维护任务已失锁");
        }
        lease.verifyExclusive();
    }

    private int collect(Progress p, MaintenanceLock.Lease lease) throws IOException {
        var due = candidates.due(p.scan, clock.instant(), LIMIT);
        if (due.isEmpty()) return 0;
        candidates.verifyOpenReferences();
        var confirmed = new ArrayList<PhysicalObject>();
        for (var evidence : due) {
            var key = evidence.key();
            lockPublication(key);
            if (candidates.referenced(key)) {
                candidates.invalidate(key);
                p.skip("REFERENCED");
                continue;
            }
            var file = inventory.current(key);
            if (!evidence.matches(file)) {
                candidates.invalidate(key);
                p.skip("CHANGED");
                continue;
            }
            confirmed.add(file);
        }
        for (var file : confirmed) {
            verifyLeases(p, lease);
            if (inventory.delete(file)) {
                p.deleted++;
                p.deletedBytes += file.bytes();
            } else p.skip("CHANGED");
            candidates.invalidate(file.key());
        }
        return due.size();
    }
}
