package com.pnas.server.backup.scrub;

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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "scrub_runs")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ScrubRun {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Enumerated(EnumType.STRING)
    private ScrubRunStatus status = ScrubRunStatus.RUNNING;

    private Instant startedAt = Instant.now();
    private Instant finishedAt;
    private int blobsChecked;
    private int blobsMissing;
    private int blobsCorrupted;

    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, Object> detail = Map.of();

    private String error;

    void recordChecked() {
        blobsChecked++;
    }

    void recordMissing() {
        blobsMissing++;
    }

    void recordCorrupted() {
        blobsCorrupted++;
    }

    void finish(Map<String, Object> detail, String error) {
        if (error != null) {
            status = ScrubRunStatus.FAILED;
        } else if (blobsMissing > 0 || blobsCorrupted > 0) {
            status = ScrubRunStatus.CORRUPTED;
        } else {
            status = ScrubRunStatus.SUCCESS;
        }
        this.detail = detail;
        this.error = error;
        finishedAt = Instant.now();
    }
}
