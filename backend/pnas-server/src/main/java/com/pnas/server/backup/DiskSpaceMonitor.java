package com.pnas.server.backup;

import com.pnas.server.backup.outbound.OutboundBackupTargetRepository;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.notify.NotificationService;
import com.pnas.server.notify.domain.NotificationLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;

@Service
public class DiskSpaceMonitor {
    private static final Logger log = LoggerFactory.getLogger(DiskSpaceMonitor.class);

    private final PnasProperties properties;
    private final OutboundBackupTargetRepository targets;
    private final DiskSpaceProbe probe;
    private final NotificationService notifications;

    DiskSpaceMonitor(PnasProperties properties, OutboundBackupTargetRepository targets, DiskSpaceProbe probe,
                     NotificationService notifications) {
        this.properties = properties;
        this.targets = targets;
        this.probe = probe;
        this.notifications = notifications;
    }

    public void checkAll() {
        long threshold = properties.backup().diskLowThresholdBytes();
        if (threshold <= 0) return;

        Set<Path> paths = new LinkedHashSet<>();
        paths.add(properties.dataDir().toAbsolutePath().normalize());
        for (String target : targets.findEnabledPaths()) {
            try {
                paths.add(Path.of(target).toAbsolutePath().normalize());
            } catch (InvalidPathException e) {
                log.warn("跳过无法解析的出站备份目标路径");
            }
        }
        for (Path path : paths) {
            check(path, threshold);
        }
    }

    private void check(Path path, long threshold) {
        long usable;
        try {
            usable = probe.usableBytes(path);
        } catch (IOException | SecurityException e) {
            log.warn("无法检查存储空间 path={} error={}", path, e.getClass().getSimpleName());
            return;
        }
        if (usable < threshold) {
            String body = "路径 %s 的可用空间为 %d 字节，低于 %d 字节的告警阈值。".formatted(path, usable, threshold);
            notifications.notifyAdminsDeduped(NotificationLevel.WARN, "DISK_SPACE_LOW", "存储空间不足", body,
                "disk-space-low:" + path, Duration.ofHours(24));
        }
    }
}
