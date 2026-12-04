package com.pnas.server.backup.outbound;

import com.pnas.server.job.JobHandler;
import com.pnas.server.job.domain.Job;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

@Component
public class OutboundBackupJobHandler implements JobHandler {
    private final OutboundBackupService backup;

    OutboundBackupJobHandler(OutboundBackupService backup) {
        this.backup = backup;
    }

    @Override
    public String type() {
        return OutboundBackupService.JOB_TYPE;
    }

    @Override
    public Map<String, Object> run(Job job) {
        UUID targetId = UUID.fromString((String) job.getPayload().get("targetId"));
        var mode = OutboundTriggerMode.valueOf((String) job.getPayload().get("triggerMode"));
        var run = backup.execute(targetId, mode);
        return Map.of("runId", run.getId().toString(), "snapshotId", run.getSnapshotId());
    }
}
