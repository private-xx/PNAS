package com.pnas.server.stream.domain;

import jakarta.persistence.Column;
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
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "transcode_assets")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TranscodeAsset {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, updatable = false, unique = true)
    private UUID fileVersionId;

    @Column(nullable = false, updatable = false)
    private UUID nodeId;

    @Column(nullable = false, updatable = false)
    private String versionSha;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TranscodeStatus status = TranscodeStatus.PENDING;

    private String videoCodec;
    private String audioCodec;
    private Integer width;
    private Integer height;
    private Long durationMs;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<String> profiles = List.of();

    private String error;

    @Column(nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(nullable = false)
    private Instant updatedAt = createdAt;

    public TranscodeAsset(UUID fileVersionId, UUID nodeId, String versionSha) {
        this.fileVersionId = fileVersionId;
        this.nodeId = nodeId;
        this.versionSha = versionSha;
    }

    public void recordProbe(String videoCodec, String audioCodec, Integer width, Integer height, Long durationMs) {
        this.videoCodec = videoCodec;
        this.audioCodec = audioCodec;
        this.width = width;
        this.height = height;
        this.durationMs = durationMs;
    }

    public void updateStatus(TranscodeStatus status, List<String> profiles, String error) {
        this.status = status;
        this.profiles = List.copyOf(profiles);
        this.error = error;
        this.updatedAt = Instant.now();
    }
}
