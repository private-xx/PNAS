package com.pnas.server.job;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.job.domain.Job;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * DB 任务队列(ADR-09)。调度器周期性调用 {@link #runDue()};测试用 {@link #claimAndRunAllNow()} 同步执行。
 *
 * <p>worker 先以独立事务领取任务，提交 RUNNING 后执行，最后由仓库落库终态。
 * 失败后的重试与死信由 {@code markFailed} 决定。</p>
 */
@Service
public class JobService {

    private static final int BACKOFF_SECONDS = 30;
    private static final Logger log = LoggerFactory.getLogger(JobService.class);

    private final JobRepository jobs;
    private final DataSource sessions;
    private final EntityManager entityManager;
    private final Map<String, JobHandler> handlers = new LinkedHashMap<>();

    public JobService(JobRepository jobs, List<JobHandler> handlerList, EntityManager entityManager,
                      DataSourceProperties properties) {
        this.sessions = new DriverManagerDataSource(properties.determineUrl(), properties.determineUsername(),
            properties.determinePassword());
        this.entityManager = entityManager;
        this.jobs = jobs;
        for (JobHandler h : handlerList) {
            handlers.put(h.type(), h);
        }
    }

    @Transactional
    public UUID enqueue(String type, Map<String, Object> payload) {
        return enqueue(type, payload, 0, 0);
    }

    /** 入队(可指定优先级与延迟执行秒数;优先级越大越先执行)。 */
    @Transactional
    public UUID enqueue(String type, Map<String, Object> payload, int priority, long delaySeconds) {
        if (!handlers.containsKey(type)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
                "未注册的任务类型: " + type);
        }
        var job = new Job();
        job.setType(type);
        job.setPayload(payload == null ? Map.of() : payload);
        job.setPriority(priority);
        job.setNextRunAt(Instant.now().plusSeconds(Math.max(0, delaySeconds)));
        return jobs.save(job).getId();
    }

    /** 执行一批到期任务(QUEUED 首发 + FAILED 重试);由调度器或测试钩子调用。 */
    public int runDue() {
        jobs.recoverInterruptedMaintenance();
        List<Job> due = jobs.findTop20ByStateInAndNextRunAtLessThanEqualOrderByPriorityDescNextRunAtAsc(
            List.of(Job.QUEUED, Job.FAILED), Instant.now());
        int executed = 0;
        for (Job job : due) {
            if (run(job, false)) executed++;
        }
        return executed;
    }

    private boolean run(Job job, boolean force) {
        if (!isMaintenance(job)) return claimAndExecute(job, force);
        // 先锁再提交 RUNNING，终态提交后才物理关闭。长任务不占用业务池，也不把会话锁还给池。
        try (var session = sessions.getConnection(); var lock = session.prepareStatement(
                "select pg_try_advisory_lock(hashtextextended('pnas:maintenance-job:' || ?::text, 0)), pg_backend_pid()")) {
            // 预览和实删共用候选集，不能交错覆盖 last_scan。竞争者仍保持排队，不消耗尝试次数。
            if ("storage.gc".equals(job.getType())) {
                try (var scan = session.createStatement(); var rows = scan.executeQuery(
                        "select pg_try_advisory_lock(hashtextextended('pnas:gc-scan', 0))")) {
                    if (!rows.next() || !rows.getBoolean(1)) return false;
                }
            }
            lock.setObject(1, job.getId());
            try (var result = lock.executeQuery()) {
                if (!result.next() || !result.getBoolean(1)) return false;
                job.setMaintenancePid(result.getInt(2));
            }
            return claimAndExecute(job, force);
        } catch (SQLException e) {
            throw new IllegalStateException("维护任务会话锁不可用", e);
        }
    }

    private boolean claimAndExecute(Job job, boolean force) {
        Instant now = Instant.now();
        if (force && job.getNextRunAt().isAfter(now)) now = job.getNextRunAt();
        if (jobs.claimDue(job.getId(), job.getAttempt(), now) != 1) return false;
        job.markRunning(now);
        execute(job);
        return true;
    }

    /** 测试钩子:同步跑一批到期任务(等价于调度器一轮)。 */
    public int claimAndRunAllNow() {
        return runDue();
    }

    /** 测试钩子:忽略退避时间,立即执行指定任务一次。 */
    public void forceRun(UUID id) {
        Job job = require(id);
        if (isMaintenance(job)) {
            run(job, true);
            return;
        }
        // 普通任务的测试钩子也允许完成已经单独领取的任务。
        job.setNextRunAt(Instant.now());
        job.markRunning(Instant.now());
        jobs.save(job);
        execute(job);
    }

    static boolean isMaintenance(Job job) {
        return "trash.expire".equals(job.getType()) || "storage.gc".equals(job.getType());
    }

    private Job requireForControl(UUID id) {
        Job job = require(id);
        if (isMaintenance(job)) {
            // 重试先由 StorageScheduler 取得树锁，取消只取任务行锁。控制器鉴权读取的
            // 实体可能已落后于并发领取或执行结果，必须在锁行时刷新一级缓存。
            entityManager.refresh(job, LockModeType.PESSIMISTIC_WRITE);
        }
        return job;
    }

    @Transactional
    public void retry(UUID id) {
        Job job = requireForControl(id);
        if (!Job.DEAD.equals(job.getState()) && !Job.FAILED.equals(job.getState())) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT,
                "只有 FAILED/DEAD 任务可以重试,当前状态: " + job.getState());
        }
        job.setState(Job.QUEUED);
        job.setAttempt(0);
        job.setError(null);
        job.setNextRunAt(Instant.now());
        job.setFinishedAt(null);
    }

    @Transactional
    public void cancel(UUID id) {
        Job job = requireForControl(id);
        if (isMaintenance(job) && Job.RUNNING.equals(job.getState())) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "运行中的维护任务不能取消");
        }
        if (Job.SUCCESS.equals(job.getState())) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "已完成的任务不能取消");
        }
        job.markDead("cancelled by admin", Instant.now());
    }

    @Transactional(readOnly = true)
    public Optional<Job> get(UUID id) {
        return jobs.findById(id);
    }

    @Transactional(readOnly = true)
    public List<Job> list(String state) {
        return state == null || state.isBlank()
            ? jobs.findAllByOrderByNextRunAtDesc()
            : jobs.findByStateOrderByNextRunAtAsc(state.toUpperCase());
    }

    @Transactional(readOnly = true)
    public boolean hasQueuedOrRunning(String type, String payloadKey, String value) {
        return jobs.hasQueuedOrRunning(type, payloadKey, value);
    }

    @Transactional(readOnly = true)
    public boolean hasQueuedOrRunning(String type) {
        return jobs.existsByTypeAndStateIn(type, List.of(Job.QUEUED, Job.RUNNING));
    }

    private void execute(Job job) {
        JobHandler handler = handlers.get(job.getType());
        if (handler == null) {
            job.markDead("未注册的任务类型: " + job.getType(), Instant.now());
            jobs.save(job);
            return;
        }
        try {
            Map<String, Object> result = handler.run(job);
            job.markSuccess(result, Instant.now());
        } catch (Exception e) {
            String message = e.getClass().getSimpleName() + ": " + e.getMessage();
            if (isMaintenance(job)) {
                message = "维护任务执行失败";
                log.warn("维护任务失败 id={} type={} attempt={}", job.getId(), job.getType(), job.getAttempt());
            } else {
                log.warn("任务失败 id={} type={} attempt={}/{}: {}", job.getId(), job.getType(),
                    job.getAttempt(), job.getMaxAttempts(), message, e);
            }
            job.markFailed(message, Instant.now(),
                Instant.now().plusSeconds((long) BACKOFF_SECONDS * Math.max(1, job.getAttempt())));
        }
        if ("storage.gc".equals(job.getType()) && !Job.SUCCESS.equals(job.getState())) {
            jobs.finishFailedGc(job.getId(), job.getAttempt(), job.getState(), job.getError(), job.getFinishedAt(),
                job.getNextRunAt());
        } else if (isMaintenance(job)) {
            jobs.finishMaintenance(job.getId(), job.getAttempt(), job.getState(), job.getError(), job.getFinishedAt(),
                job.getNextRunAt(), job.getResult());
        } else {
            jobs.save(job);
        }
    }

    private Job require(UUID id) {
        return jobs.findById(id).orElseThrow(() -> new BusinessException(
            ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "任务不存在: " + id));
    }
}
