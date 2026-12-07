package com.pnas.server.stream.domain;

import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Entity
@Table(name = "playback_progress")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PlaybackProgress {

    @EmbeddedId
    private PlaybackProgressId id;
    private double positionSec;
    private Double durationSec;
    private boolean completed;
    private Instant updatedAt;
}
