package com.pnas.server.backup.scrub;

import com.pnas.server.job.JobHandler;
import com.pnas.server.job.domain.Job;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
class ScrubJobHandler implements JobHandler {
    private final ScrubService scrub;

    ScrubJobHandler(ScrubService scrub) {
        this.scrub = scrub;
    }

    @Override
    public String type() {
        return ScrubService.JOB_TYPE;
    }

    @Override
    public Map<String, Object> run(Job job) {
        ScrubRun run = scrub.execute();
        if (run.getStatus() == ScrubRunStatus.FAILED) {
            throw new IllegalStateException(run.getError());
        }
        return Map.of("runId", run.getId().toString(), "status", run.getStatus().name());
    }
}
