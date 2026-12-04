package com.pnas.server.backup.outbound;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
@ConditionalOnProperty(name = "pnas.jobs.scheduler-enabled", havingValue = "true", matchIfMissing = true)
class OutboundBackupScheduler {
    private final OutboundBackupService backup;

    OutboundBackupScheduler(OutboundBackupService backup) {
        this.backup = backup;
    }

    @Scheduled(fixedDelayString = "${pnas.backup.outbound-poll-ms:60000}")
    void tick() {
        backup.enqueueDue(Instant.now());
    }
}
