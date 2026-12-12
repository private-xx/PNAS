package com.pnas.server.backup.scrub;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.job.JobService;
import com.pnas.server.notify.NotificationService;
import com.pnas.server.notify.domain.NotificationLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class ScrubService {
    static final String JOB_TYPE = "backup.scrub";

    private static final Logger log = LoggerFactory.getLogger(ScrubService.class);
    private static final String AUDIT_RESOURCE = "SCRUB_RUN";
    private static final int PAGE_SIZE = 500;
    private static final int SAMPLE_LIMIT = 50;
    private static final RowMapper<Block> BLOCK_ROW = (row, index) -> new Block(row.getString(1), row.getLong(2));
    private static final String BLOCKS = "select distinct blob_hash, size_bytes from version_chunks";
    private static final String ORDER_AND_LIMIT = " order by blob_hash, size_bytes limit ?";

    private final MaintenanceLock maintenance;
    private final ScrubRunRepository runs;
    private final BlobStore blobs;
    private final ObjectProvider<JobService> jobs;
    private final AuditService audit;
    private final NotificationService notifications;
    private final JdbcTemplate jdbc;
    private final PnasProperties properties;
    private final TransactionTemplate transactions;
    private final TransactionTemplate scanTransaction;

    ScrubService(ScrubRunRepository runs, BlobStore blobs, ObjectProvider<JobService> jobs, AuditService audit,
                 NotificationService notifications, JdbcTemplate jdbc, PnasProperties properties,
                 PlatformTransactionManager transactionManager, MaintenanceLock maintenance) {
        this.maintenance = maintenance;
        this.runs = runs;
        this.blobs = blobs;
        this.jobs = jobs;
        this.audit = audit;
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.properties = properties;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.scanTransaction = new TransactionTemplate(transactionManager);
        this.scanTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.scanTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID enqueueRun(SessionPrincipal me) {
        runs.lockEnqueue();
        if (jobs.getObject().hasQueuedOrRunning(JOB_TYPE)) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "已有完整性巡检任务正在排队或执行中");
        }
        return enqueue(me.userId());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void enqueueDue(Instant now) {
        runs.lockEnqueue();
        Duration interval = Duration.ofHours(Math.max(1, properties.backup().scrubIntervalHours()));
        boolean due = runs.findFirstByOrderByStartedAtDescIdDesc()
            .map(run -> !run.getStartedAt().plus(interval).isAfter(now)).orElse(true);
        if (due && !jobs.getObject().hasQueuedOrRunning(JOB_TYPE)) {
            enqueue(null);
        }
    }

    @Transactional(readOnly = true)
    public List<ScrubRun> listRuns(int limit) {
        return runs.findByOrderByStartedAtDescIdDesc(PageRequest.ofSize(Math.clamp(limit, 1, 200)));
    }

    public ScrubRun execute() {
        return scanTransaction.execute(scan -> {
            maintenance.sharedUntilCompletion();
            // 重试或强制执行也须竞争同一把锁。未获锁的任务交由队列退避。
            if (!runs.tryLockExecution()) throw new IllegalStateException("已有完整性巡检正在执行");

            ScrubRun run = Objects.requireNonNull(transactions.execute(status -> runs.save(new ScrubRun())));
            var missing = new ArrayList<String>();
            var corrupted = new ArrayList<Map<String, Object>>();
            String error = null;
            try {
                inspect(run, missing, corrupted);
            } catch (IOException | RuntimeException e) {
                error = e instanceof IOException ? "读取源数据块失败" : "完整性巡检执行失败";
                log.warn("完整性巡检中止 run={} error={}", run.getId(), e.getClass().getSimpleName());
                scan.setRollbackOnly();
            }
            boolean truncated = run.getBlobsMissing() > SAMPLE_LIMIT || run.getBlobsCorrupted() > SAMPLE_LIMIT;
            Map<String, Object> detail = missing.isEmpty() && corrupted.isEmpty() ? Map.of()
                : Map.of("missing", missing, "corrupted", corrupted, "truncated", truncated);
            run.finish(detail, error);
            transactions.executeWithoutResult(status -> {
                runs.save(run);
                audit.record(null, "SCRUB_FINISH", AUDIT_RESOURCE, run.getId().toString(), Map.of(
                    "runId", run.getId().toString(), "status", run.getStatus().name(),
                    "blobsChecked", run.getBlobsChecked(), "blobsMissing", run.getBlobsMissing(),
                    "blobsCorrupted", run.getBlobsCorrupted()));
            });
            if (run.getStatus() != ScrubRunStatus.SUCCESS) notifyAdmins(run);
            return run;
        });
    }

    private UUID enqueue(UUID actorId) {
        UUID id = jobs.getObject().enqueue(JOB_TYPE, Map.of());
        audit.record(actorId, "SCRUB_TRIGGER", AUDIT_RESOURCE, id.toString(), Map.of("jobId", id.toString()));
        return id;
    }

    private void inspect(ScrubRun run, List<String> missing, List<Map<String, Object>> corrupted) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        List<Block> page = jdbc.query(BLOCKS + ORDER_AND_LIMIT, BLOCK_ROW, PAGE_SIZE);
        while (!page.isEmpty()) {
            for (Block block : page) {
                run.recordChecked();
                if (!checkBlock(block, buffer, run, corrupted)) {
                    run.recordMissing();
                    if (missing.size() < SAMPLE_LIMIT) missing.add(block.sha256());
                }
            }
            if (page.size() < PAGE_SIZE) break;
            // 同一哈希的长度记录可能不一致，两个字段都参与游标以免漏掉页边界上的块。
            Block last = page.getLast();
            page = jdbc.query(BLOCKS + " where (blob_hash, size_bytes) > (?, ?)" + ORDER_AND_LIMIT,
                BLOCK_ROW, last.sha256(), last.sizeBytes(), PAGE_SIZE);
        }
    }

    private boolean checkBlock(Block block, byte[] buffer, ScrubRun run,
                               List<Map<String, Object>> corrupted) throws IOException {
        String sha = block.sha256();
        if (!blobs.exists(sha)) return false;

        var digest = Sha256.newDigest();
        long actualSize = 0;
        try (var input = blobs.open(sha)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
                actualSize += count;
            }
        } catch (NoSuchFileException e) {
            return false;
        }
        String actualSha = HexFormat.of().formatHex(digest.digest());
        if (actualSize != block.sizeBytes() || !actualSha.equals(sha)) {
            run.recordCorrupted();
            if (corrupted.size() < SAMPLE_LIMIT) {
                corrupted.add(Map.of("sha256", sha, "expectedSize", block.sizeBytes(),
                    "actualSize", actualSize, "actualSha256", actualSha));
            }
        }
        return true;
    }

    private void notifyAdmins(ScrubRun run) {
        boolean failed = run.getStatus() == ScrubRunStatus.FAILED;
        String title = failed ? "数据完整性巡检失败" : "数据完整性巡检发现异常";
        String counts = "巡检 %s 已检查 %d 个数据块，缺失 %d 个，损坏 %d 个。"
            .formatted(run.getId(), run.getBlobsChecked(), run.getBlobsMissing(), run.getBlobsCorrupted());
        String body = failed ? counts + "中止原因：" + run.getError() : counts;
        try {
            transactions.executeWithoutResult(status -> notifications.notifyAdminsDeduped(NotificationLevel.CRITICAL,
                "SCRUB_CORRUPTION", title, body, "scrub-corruption", Duration.ofHours(6)));
        } catch (RuntimeException e) {
            log.warn("无法发送完整性巡检告警 run={}", run.getId());
        }
    }

    private record Block(String sha256, long sizeBytes) {}
}
