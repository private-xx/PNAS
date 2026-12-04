package com.pnas.server.backup.outbound;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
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
@Table(name = "outbound_backup_runs")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OutboundBackupRun {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    private UUID targetId;

    @Enumerated(EnumType.STRING)
    private OutboundTriggerMode triggerMode;

    @Enumerated(EnumType.STRING)
    private OutboundRunStatus status = OutboundRunStatus.RUNNING;

    private String snapshotId;
    private Instant startedAt = Instant.now();
    private Instant finishedAt;
    private long dbBytes;
    private int blobsTotal;
    private int blobsCopied;
    private int blobsSkipped;
    private long bytesCopied;
    private int prunedSnapshots;
    private String error;

    OutboundBackupRun(UUID targetId, OutboundTriggerMode triggerMode) {
        this.targetId = targetId;
        this.triggerMode = triggerMode;
    }

    void recordDatabase(long bytes, int blobs) {
        dbBytes = bytes;
        blobsTotal = blobs;
    }

    void recordCopied(long size) {
        blobsCopied++;
        bytesCopied += size;
    }

    void recordSkipped() {
        blobsSkipped++;
    }

    void recordPublication(String id) {
        snapshotId = id;
    }

    void recordPruned() {
        prunedSnapshots++;
    }

    void finish(String error, Instant at) {
        status = error == null ? OutboundRunStatus.SUCCESS : OutboundRunStatus.FAILED;
        this.error = error;
        finishedAt = at;
    }
}
