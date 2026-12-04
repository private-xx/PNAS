package com.pnas.server.common;

import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "pnas")
public record PnasProperties(
        Path dataDir,
        Security security,
        Upload upload,
        Bootstrap bootstrap,
        @DefaultValue Backup backup) {
    public PnasProperties {
        if (backup == null) backup = new Backup(List.of("pg_dump"), 60000, 1073741824, 168, 300000, 1800);
    }

    public record Security(boolean requireTls) {}
    public record Upload(int chunkSize) {}
    public record Bootstrap(String adminUsername, String adminPassword) {}
    public record Backup(
        @DefaultValue("pg_dump") List<String> pgDumpCommand,
        @DefaultValue("60000") long outboundPollMs,
        @DefaultValue("1073741824") long diskLowThresholdBytes,
        @DefaultValue("168") int scrubIntervalHours,
        @DefaultValue("300000") long diskCheckMs,
        @DefaultValue("1800") long pgDumpTimeoutSeconds) {
        public Backup {
            if (pgDumpTimeoutSeconds <= 0) pgDumpTimeoutSeconds = 1800;
        }
    }
}
