package com.pnas.server.backup;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "pnas.jobs.scheduler-enabled", havingValue = "true", matchIfMissing = true)
class DiskSpaceScheduler {
    private final DiskSpaceMonitor monitor;

    DiskSpaceScheduler(DiskSpaceMonitor monitor) {
        this.monitor = monitor;
    }

    @Scheduled(fixedDelayString = "${pnas.backup.disk-check-ms:300000}")
    void tick() {
        monitor.checkAll();
    }
}
