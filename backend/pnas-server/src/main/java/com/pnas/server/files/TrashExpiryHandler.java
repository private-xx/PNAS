package com.pnas.server.files;

import com.pnas.server.common.error.BusinessException;
import com.pnas.server.job.JobHandler;
import com.pnas.server.job.MaintenanceExecution;
import com.pnas.server.job.domain.Job;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class TrashExpiryHandler implements JobHandler {
    static final String TYPE = "trash.expire";
    private final NodeRepository nodes;
    private final TrashPurgeService purge;
    private final MaintenanceExecution execution;

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Map<String, Object> run(Job job) {
        try {
            return scan(job);
        } catch (RuntimeException ex) {
            // JobService 会把异常消息持久化；不向任务中心暴露数据库参数或路径。
            throw new IllegalStateException("回收站过期扫描失败", ex);
        }
    }

    private Map<String, Object> scan(Job job) {
        var payload = job.getPayload();
        boolean preview = !Boolean.FALSE.equals(payload.get("dryRun"));
        Integer trial = (Integer) payload.get("retentionDays");
        if (trial != null) {
            if (!preview) throw new IllegalArgumentException("实删不能试算");
            StoragePolicyService.validateDays(trial);
        }
        UUID actor = payload.containsKey("actorId") ? UUID.fromString(payload.get("actorId").toString()) : null;
        var batches = nodes.findTrashBatches();
        int candidates = 0, deleted = 0, failed = 0;
        Map<String, Integer> reasons = new HashMap<>();
        for (var batch : batches) {
            try {
                var outcome = purge.expire(job, batch, actor, preview, trial);
                switch (outcome) {
                    case CANDIDATE -> candidates++;
                    case DELETED -> { candidates++; deleted++; }
                    default -> reasons.merge(outcome.name(), 1, Integer::sum);
                }
            } catch (DataAccessException | TransactionException | BusinessException ex) {
                // 只有仍能证明本轮资格，才可把异常视作局部失败继续处理下一棵树。
                execution.require(job);
                failed++;
                reasons.merge("TREE_FAILED", 1, Integer::sum);
            }
        }
        // 以树为单位；清除元数据不承诺物理释放任何字节。
        Map<String, Object> result = Map.of("dryRun", preview, "scanned", batches.size(),
            "protected", batches.size() - candidates - failed, "candidates", candidates, "deleted", deleted,
            "failed", failed, "candidateBytes", 0L, "deletedBytes", 0L, "skipReasons", reasons);
        execution.summary(job, actor, "TRASH_EXPIRE", result);
        return result;
    }
}
