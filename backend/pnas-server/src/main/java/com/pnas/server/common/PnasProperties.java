package com.pnas.server.common;

import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.Name;

@ConfigurationProperties(prefix = "pnas")
public record PnasProperties(
        Path dataDir,
        Security security,
        Upload upload,
        Bootstrap bootstrap,
        @DefaultValue Backup backup,
        @DefaultValue Stream stream,
        @Name("notify") @DefaultValue Notify notificationSettings) {
    @ConstructorBinding
    public PnasProperties {
        if (backup == null) backup = new Backup(List.of("pg_dump"), 60000, 1073741824, 168, 300000, 1800);
        if (stream == null) stream = new Stream("ffmpeg", "ffprobe", 30, 1800, 7200, 4, true);
        if (notificationSettings == null) notificationSettings = new Notify(false, 10, 2);
    }

    public PnasProperties(Path dataDir, Security security, Upload upload, Bootstrap bootstrap, Backup backup,
                          Stream stream) {
        this(dataDir, security, upload, bootstrap, backup, stream, null);
    }

    public PnasProperties(Path dataDir, Security security, Upload upload, Bootstrap bootstrap, Backup backup) {
        this(dataDir, security, upload, bootstrap, backup, null);
    }

    public record Security(boolean requireTls) {}
    public record Upload(int chunkSize) {}
    public record Bootstrap(String adminUsername, String adminPassword) {}
    public record Notify(
        @DefaultValue("false") boolean webhookAllowPrivateAddresses,
        @DefaultValue("10") long webhookTimeoutSeconds,
        @DefaultValue("2") int webhookMaxRetries) {
        public Notify {
            webhookTimeoutSeconds = Math.max(1, webhookTimeoutSeconds);
            webhookMaxRetries = Math.max(0, webhookMaxRetries);
        }
    }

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

    public record Stream(
        @DefaultValue("ffmpeg") String ffmpegBin,
        @DefaultValue("ffprobe") String ffprobeBin,
        @DefaultValue("30") long probeTimeoutSeconds,
        @DefaultValue("1800") long transcodeTimeoutSeconds,
        @DefaultValue("7200") long ticketTtlSeconds,
        @DefaultValue("4") int hlsSegmentSeconds,
        @DefaultValue("true") boolean ffmpegThumbnailsEnabled) {
        public Stream {
            if (ffmpegBin == null || ffmpegBin.isBlank()) ffmpegBin = "ffmpeg";
            if (ffprobeBin == null || ffprobeBin.isBlank()) ffprobeBin = "ffprobe";
            if (probeTimeoutSeconds <= 0) probeTimeoutSeconds = 30;
            if (transcodeTimeoutSeconds <= 0) transcodeTimeoutSeconds = 1800;
            if (ticketTtlSeconds <= 0) ticketTtlSeconds = 7200;
            if (hlsSegmentSeconds <= 0) hlsSegmentSeconds = 4;
        }
    }
}
