package com.pnas.server.backup.scrub;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "pnas.jobs.scheduler-enabled", havingValue = "true", matchIfMissing = true)
class ScrubScheduler {
    private final ScrubService scrub;

    ScrubScheduler(ScrubService scrub) {
        this.scrub = scrub;
    }

    // 每小时检查到期时间，避免服务重启把下一轮巡检再推迟一个完整周期。
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    void tick() {
        scrub.enqueueDue(Instant.now());
    }
}
