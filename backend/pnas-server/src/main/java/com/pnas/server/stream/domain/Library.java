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
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "libraries")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Library {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;
    private String name;
    private UUID rootNodeId;

    @Enumerated(EnumType.STRING)
    private LibraryType type;

    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, Object> options;

    @Column(updatable = false)
    private UUID createdBy;

    @Column(updatable = false)
    private Instant createdAt = Instant.now();

    private Instant updatedAt;

    public Library(String name, UUID rootNodeId, LibraryType type, Map<String, Object> options, UUID createdBy) {
        this.createdBy = createdBy;
        update(name, rootNodeId, type, options);
    }

    public void update(String name, UUID rootNodeId, LibraryType type, Map<String, Object> options) {
        this.name = name;
        this.rootNodeId = rootNodeId;
        this.type = type;
        this.options = options;
        this.updatedAt = Instant.now();
    }
}
