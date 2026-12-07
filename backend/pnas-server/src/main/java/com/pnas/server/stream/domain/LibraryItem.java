package com.pnas.server.stream.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "library_items")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class LibraryItem {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(updatable = false)
    private UUID libraryId;

    @Column(updatable = false)
    private UUID nodeId;

    private String title;
    private Integer releaseYear;
    private Integer seasonNo;
    private Integer episodeNo;
    private String overview = "";
    private String posterSha;

    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, Object> meta = Map.of();

    private boolean manualOverride;

    @Column(updatable = false)
    private Instant createdAt = Instant.now();

    private Instant updatedAt = createdAt;

    public LibraryItem(UUID libraryId, UUID nodeId) {
        this.libraryId = libraryId;
        this.nodeId = nodeId;
    }

    public void applyScrape(String title, Integer releaseYear, Integer seasonNo, Integer episodeNo) {
        if (manualOverride || (Objects.equals(this.title, title) && Objects.equals(this.releaseYear, releaseYear)
                && Objects.equals(this.seasonNo, seasonNo) && Objects.equals(this.episodeNo, episodeNo))) {
            return;
        }
        setMetadata(title, releaseYear, seasonNo, episodeNo);
        updatedAt = Instant.now();
    }

    public void edit(String title, Integer releaseYear, Integer seasonNo, Integer episodeNo, String overview) {
        setMetadata(title, releaseYear, seasonNo, episodeNo);
        this.overview = overview;
        manualOverride = true;
        updatedAt = Instant.now();
    }

    public void setPoster(String sha) {
        posterSha = sha;
        manualOverride = true;
        updatedAt = Instant.now();
    }

    private void setMetadata(String title, Integer releaseYear, Integer seasonNo, Integer episodeNo) {
        this.title = title;
        this.releaseYear = releaseYear;
        this.seasonNo = seasonNo;
        this.episodeNo = episodeNo;
    }
}
