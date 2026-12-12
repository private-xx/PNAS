package com.pnas.server.files;

import com.pnas.server.common.MutationLock;
import com.pnas.server.job.domain.Job;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.util.AopTestUtils;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.time.temporal.ChronoUnit.DAYS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TrashExecutionIntegrationTest extends TrashTestBase {
    @SpyBean TrashExpiryHandler handler;
    @SpyBean MutationLock tree;

    @ParameterizedTest
    @ValueSource(strings = {"pid", "attempt"})
    void lostOwnershipInsideSecondTreeStopsScan(String change) throws Exception {
        UUID first = trash(dir(home), DUE.minus(2, DAYS));
        UUID next = trash(dir(home), DUE.minus(1, DAYS));
        UUID last = trash(dir(home), DUE);
        policy(30, true, false).andExpect(status().isOk());
        UUID id = enqueue(DELETE);
        var running = new AtomicReference<Job>();
        var trees = new AtomicInteger();
        doAnswer(call -> {
            running.set(call.getArgument(0));
            return call.callRealMethod();
        }).when(handler).run(any());
        doAnswer(call -> {
            call.callRealMethod();
            if (trees.incrementAndGet() == 2) {
                // 模拟本轮持锁身份失效，不对任何连接发信号。
                var job = running.get();
                if (change.equals("pid")) job.setMaintenancePid(-1);
                else job.setAttempt(job.getAttempt() + 1);
            }
            return null;
        }).when(AopTestUtils.<MutationLock>getUltimateTargetObject(tree)).acquire();
        jobs.forceRun(id);
        assertThat(nodes.existsById(first)).isFalse();
        assertThat(nodes.existsById(next)).isTrue();
        assertThat(nodes.existsById(last)).isTrue();
        assertThat(trees).hasValue(2);
        assertThat(jobs.get(id).orElseThrow().getState()).isNotEqualTo(Job.SUCCESS);
        assertThat(jdbc.queryForList("select id from audit_events where action='TRASH_EXPIRE' and resource_id=?",
            id.toString())).isEmpty();
    }

    @Test
    void staleFinisherCannotOverwriteNewRunWithSameAttempt() throws Exception {
        UUID id = enqueue("{\"type\":\"TRASH\"}");
        doAnswer(call -> {
            Object result = call.callRealMethod();
            // 模拟恢复、人工 retry 后 attempt 相同、领取时间已换的新轮次。
            jdbc.update("update jobs set started_at=started_at+interval '1 second', result='{\"newRun\":true}' where id=?", id);
            return result;
        }).when(handler).run(any());
        jobs.forceRun(id);
        var later = jobs.get(id).orElseThrow();
        assertThat(later.getState()).isEqualTo(Job.RUNNING);
        assertThat(later.getResult()).containsEntry("newRun", true);
    }
}
