package com.pnas.server.backup.outbound;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.job.JobService;
import com.pnas.server.notify.NotificationService;
import com.pnas.server.notify.domain.NotificationLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class OutboundBackupService {
    static final String JOB_TYPE = "backup.outbound";

    private static final Logger log = LoggerFactory.getLogger(OutboundBackupService.class);
    private static final String AUDIT_RESOURCE = "OUTBOUND_BACKUP_TARGET";

    private final OutboundBackupTargetRepository targets;
    private final OutboundBackupRunRepository runs;
    private final OutboundPaths paths;
    private final OutboundSnapshotStore snapshots;
    private final ObjectProvider<JobService> jobs;
    private final AuditService audit;
    private final NotificationService notifications;
    private final DataSource dataSource;
    private final TransactionTemplate transactions;

    OutboundBackupService(OutboundBackupTargetRepository targets, OutboundBackupRunRepository runs,
                          OutboundPaths paths, OutboundSnapshotStore snapshots, ObjectProvider<JobService> jobs,
                          AuditService audit, NotificationService notifications, DataSource dataSource,
                          PlatformTransactionManager transactionManager) {
        this.targets = targets;
        this.runs = runs;
        this.paths = paths;
        this.snapshots = snapshots;
        this.jobs = jobs;
        this.audit = audit;
        this.notifications = notifications;
        this.dataSource = dataSource;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record TargetInput(String name, String kind, String path, Integer retentionCount,
                              Integer intervalHours, Boolean enabled) {}

    public record TargetDto(UUID id, String name, String kind, String path, int retentionCount, int intervalHours,
                            boolean enabled, Instant lastRunAt, Instant createdAt, Instant updatedAt,
                            OutboundBackupRun lastRun) {
        static TargetDto from(OutboundBackupTarget target, OutboundBackupRun latest) {
            return new TargetDto(target.getId(), target.getName(), target.getKind(), target.getPath(),
                target.getRetentionCount(), target.getIntervalHours(), target.isEnabled(), target.getLastRunAt(),
                target.getCreatedAt(), target.getUpdatedAt(), latest);
        }
    }

    @Transactional(readOnly = true)
    public List<TargetDto> listTargets() {
        var latest = runs.findLatestByTarget().stream()
            .collect(Collectors.toMap(OutboundBackupRun::getTargetId, run -> run));
        return targets.findAllByOrderByNameAsc().stream()
            .map(target -> TargetDto.from(target, latest.get(target.getId()))).toList();
    }

    @Transactional
    public TargetDto create(SessionPrincipal me, TargetInput input) {
        targets.lockConfiguration();
        validateKind(input.kind());
        String name = validateName(input.name(), null);
        String path = paths.validate(input.path(), null).toString();
        int retention = positiveOrDefault(input.retentionCount(), 7, "保留份数");
        int interval = positiveOrDefault(input.intervalHours(), 24, "备份间隔小时数");
        boolean enabled = input.enabled() == null || input.enabled();
        var target = targets.save(new OutboundBackupTarget(name, path, retention, interval, enabled));
        record(me.userId(), "OUTBOUND_TARGET_CREATE", target.getId(), Map.of("name", name));
        return TargetDto.from(target, null);
    }

    public TargetDto update(SessionPrincipal me, UUID id, TargetInput input) {
        return withTargetLock(id, () -> transactions.execute(status -> {
            targets.lockConfiguration();
            var target = require(id);
            validateKind(input.kind());
            String name = input.name() == null ? target.getName() : validateName(input.name(), id);
            String path = paths.validate(input.path() == null ? target.getPath() : input.path(), id).toString();
            int retention = positiveOrDefault(input.retentionCount(), target.getRetentionCount(), "保留份数");
            int interval = positiveOrDefault(input.intervalHours(), target.getIntervalHours(), "备份间隔小时数");
            boolean enabled = input.enabled() == null ? target.isEnabled() : input.enabled();
            target.update(name, path, retention, interval, enabled);
            record(me.userId(), "OUTBOUND_TARGET_UPDATE", id, Map.of("name", name));
            var latest = runs.findByTargetIdOrderByStartedAtDescIdDesc(id, PageRequest.ofSize(1));
            return TargetDto.from(target, latest.isEmpty() ? null : latest.getFirst());
        }));
    }

    public void delete(SessionPrincipal me, UUID id) {
        withTargetLock(id, () -> transactions.execute(status -> {
            targets.lockConfiguration();
            var target = require(id);
            targets.delete(target);
            record(me.userId(), "OUTBOUND_TARGET_DELETE", id, Map.of("name", target.getName()));
            return null;
        }));
    }

    @Transactional(readOnly = true)
    public List<OutboundBackupRun> listRuns(UUID id, int limit) {
        require(id);
        return runs.findByTargetIdOrderByStartedAtDescIdDesc(id, PageRequest.ofSize(Math.clamp(limit, 1, 200)));
    }

    @Transactional
    public UUID enqueueRun(SessionPrincipal me, UUID targetId) {
        targets.lockConfiguration();
        require(targetId);
        UUID jobId = enqueue(targetId, OutboundTriggerMode.MANUAL);
        record(me.userId(), "OUTBOUND_BACKUP_TRIGGER", targetId, Map.of("jobId", jobId.toString()));
        return jobId;
    }

    @Transactional
    public void enqueueDue(Instant now) {
        targets.lockConfiguration();
        for (var target : targets.findDue(now)) {
            UUID id = target.getId();
            if (!jobs.getObject().hasQueuedOrRunning(JOB_TYPE, "targetId", id.toString())) {
                enqueue(id, OutboundTriggerMode.SCHEDULED);
            }
        }
    }

    public OutboundBackupRun execute(UUID targetId, OutboundTriggerMode mode) {
        return withTargetLock(targetId, () -> {
            OutboundBackupTarget target = require(targetId);
            OutboundBackupRun run = transactions.execute(status -> runs.save(new OutboundBackupRun(targetId, mode)));
            try {
                var root = paths.validate(target.getPath(), targetId);
                snapshots.publish(root, target.getRetentionCount(), run);
                transactions.executeWithoutResult(status -> {
                    // 到期扫描在同一锁下读 lastRunAt 并检查队列状态。
                    targets.lockConfiguration();
                    run.finish(null, Instant.now());
                    runs.save(run);
                    require(targetId).completeRun(run.getFinishedAt());
                    recordFinish(run);
                });
                return run;
            } catch (IOException | RuntimeException e) {
                String reason = switch (e) {
                    case OutboundSnapshotStore.BackupFailure failure -> failure.getMessage();
                    case BusinessException ignored -> "备份目标路径无效或与其他存储目录重叠";
                    case IOException ignored -> "读写备份目录失败";
                    default -> "出站备份执行失败";
                };
                finishFailed(run, reason);
                // 队列会持久化并记录这个异常。底层异常可能含连接凭据。
                throw new IllegalStateException(reason);
            }
        });
    }

    private void finishFailed(OutboundBackupRun run, String reason) {
        run.finish(reason, Instant.now());
        transactions.executeWithoutResult(status -> runs.save(run));
        try {
            transactions.executeWithoutResult(status -> recordFinish(run));
        } catch (RuntimeException e) {
            log.warn("无法记录出站备份失败审计 run={}", run.getId());
        }
        try {
            transactions.executeWithoutResult(status -> notifications.notifyAdminsDeduped(NotificationLevel.WARN,
                "OUTBOUND_BACKUP_FAILED", "NAS 出站备份失败", "目标 " + run.getTargetId() + "：" + reason,
                "outbound-failed:" + run.getTargetId(), Duration.ofHours(6)));
        } catch (RuntimeException e) {
            log.warn("无法发送出站备份失败告警 run={}", run.getId());
        }
    }

    private void recordFinish(OutboundBackupRun run) {
        Map<String, Object> detail = new HashMap<>();
        detail.put("runId", run.getId().toString());
        detail.put("triggerMode", run.getTriggerMode().name());
        detail.put("status", run.getStatus().name());
        if (run.getSnapshotId() != null) detail.put("snapshotId", run.getSnapshotId());
        if (run.getError() != null) detail.put("error", run.getError());
        record(null, "OUTBOUND_BACKUP_FINISH", run.getTargetId(), detail);
    }

    private UUID enqueue(UUID id, OutboundTriggerMode mode) {
        return jobs.getObject().enqueue(JOB_TYPE, Map.of("targetId", id.toString(), "triggerMode", mode.name()));
    }

    private void record(UUID actor, String action, UUID id, Map<String, Object> detail) {
        audit.record(actor, action, AUDIT_RESOURCE, id.toString(), detail);
    }

    private OutboundBackupTarget require(UUID id) {
        return targets.findById(id).orElseThrow(() -> new BusinessException(
            ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "备份目标不存在"));
    }

    private String validateName(String raw, UUID id) {
        if (raw == null || raw.isBlank()) throw badRequest("备份目标名称必填");
        String name = raw.strip();
        if (targets.findByName(name).filter(target -> !target.getId().equals(id)).isPresent()) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "备份目标名称已存在");
        }
        return name;
    }

    private static void validateKind(String kind) {
        if (kind != null && !kind.equals("LOCAL_DIR")) throw badRequest("备份目标类型必须为 LOCAL_DIR");
    }

    private static int positiveOrDefault(Integer provided, int fallback, String label) {
        if (provided == null) return fallback;
        if (provided < 1) throw badRequest(label + "至少为 1");
        return provided;
    }

    private static BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, message);
    }

    private <T> T withTargetLock(UUID id, Supplier<T> work) {
        // 独立事务只持有锁，RUNNING 和终态由各自事务提交。等待时释放连接。
        for (;;) {
            try (var connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                boolean acquired;
                try (var lock = connection.prepareStatement(
                    "select pg_try_advisory_xact_lock(hashtextextended(?, 0))")) {
                    lock.setString(1, "outbound-target:" + id);
                    try (var result = lock.executeQuery()) {
                        acquired = result.next() && result.getBoolean(1);
                    }
                }
                if (acquired) {
                    try {
                        return work.get();
                    } finally {
                        connection.rollback();
                    }
                }
                connection.rollback();
            } catch (SQLException e) {
                throw new IllegalStateException("无法获取出站备份目标锁");
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待出站备份目标锁时被中断");
            }
        }
    }
}
