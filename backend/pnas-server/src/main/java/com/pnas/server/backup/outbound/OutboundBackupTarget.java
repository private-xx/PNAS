package com.pnas.server.backup.outbound;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "outbound_backup_targets")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OutboundBackupTarget {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    private String name;
    private String kind = "LOCAL_DIR";
    private String path;
    private int retentionCount;
    private int intervalHours;
    private boolean enabled;
    private Instant lastRunAt;

    @Column(updatable = false)
    private Instant createdAt = Instant.now();

    private Instant updatedAt;

    OutboundBackupTarget(String name, String path, int retentionCount, int intervalHours, boolean enabled) {
        update(name, path, retentionCount, intervalHours, enabled);
    }

    void update(String name, String path, int retentionCount, int intervalHours, boolean enabled) {
        this.name = name;
        this.path = path;
        this.retentionCount = retentionCount;
        this.intervalHours = intervalHours;
        this.enabled = enabled;
        this.updatedAt = Instant.now();
    }

    void completeRun(Instant at) {
        lastRunAt = at;
    }
}
