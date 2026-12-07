package com.pnas.server.stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.common.PnasProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class FfmpegTranscodeEngineTest {

    @TempDir Path tmp;

    private final FfmpegTranscodeEngine engine = engine("ffmpeg", "ffprobe", 30, 1800);

    @Test
    void probesMp4AndDistinguishesContainerAndCodecCompatibility() throws Exception {
        Path mp4 = video(tmp.resolve("clip.mp4"), 360, "libx264", true);
        var probe = engine.probe(mp4);
        assertThat(probe.formatName().split(",")).contains("mp4");
        assertThat(probe.videoCodec()).isEqualTo("h264");
        assertThat(probe.audioCodec()).isEqualTo("aac");
        assertThat(probe.width()).isEqualTo(640);
        assertThat(probe.height()).isEqualTo(360);
        assertThat(probe.durationMs()).isBetween(990L, 1050L);
        assertThat(engine.isDirectPlayable(probe, "CLIP.MP4")).isTrue();
        assertThat(engine.isDirectPlayable(probe, "clip.mkv")).isFalse();
        assertThat(engine.isDirectPlayable(new TranscodeEngine.ProbeResult(
            "fake-mp4", "h264", null, 640, 360, 1000L), "clip.mp4")).isFalse();
        assertThat(engine.isDirectPlayable(new TranscodeEngine.ProbeResult(
            "matroska,webm", "vp9", "opus", 640, 360, 1000L), "clip.webm")).isTrue();
    }

    @Test
    void producesTwoValidatedHlsVariantsFrom720p() throws Exception {
        Path mkv = video(tmp.resolve("clip.mkv"), 720, "mpeg4", true);
        var probe = engine.probe(mkv);
        assertThat(probe.videoCodec()).isEqualTo("mpeg4");
        assertThat(engine.isDirectPlayable(probe, "clip.mkv")).isFalse();
        Path staging = tmp.resolve("hls");
        assertThat(engine.transcodeHls(mkv, staging, probe, 4)).containsExactly("720p", "480p");
        assertThat(Files.readString(staging.resolve("master.m3u8")))
            .contains("RESOLUTION=1280x720", "720p/index.m3u8", "RESOLUTION=854x480", "480p/index.m3u8");
        assertVariant(staging, "720p", 720, "aac");
        assertVariant(staging, "480p", 480, "aac");
    }

    @Test
    void preservesLowResolutionAndEncodesWithoutAudio() throws Exception {
        Path mkv = video(tmp.resolve("silent.mkv"), 360, "mpeg4", false);
        var probe = engine.probe(mkv);
        assertThat(probe.audioCodec()).isNull();
        Path staging = tmp.resolve("hls");
        assertThat(engine.transcodeHls(mkv, staging, probe, 4)).containsExactly("source");
        assertThat(Files.readString(staging.resolve("master.m3u8"))).contains("RESOLUTION=640x360");
        assertVariant(staging, "source", 360, null);
    }

    @Test
    void timesOutProbeWithoutLeakingPathsOrLeavingChildAlive() throws Exception {
        Path marker = tmp.resolve("child.pid");
        Path script = sleepScript(marker);
        var slowProbe = engine("ffmpeg", script.toString(), 1, 1800);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
            assertThatIOException().isThrownBy(() -> slowProbe.probe(tmp.resolve("private-name.mkv")))
                .withMessageContaining("超时").withMessageNotContaining(tmp.toString()));
        assertChildTerminated(marker);
    }

    @Test
    void timesOutTranscodeAndLeavesNoStagingFiles() throws Exception {
        Path marker = tmp.resolve("child.pid");
        Path script = sleepScript(marker);
        var slowEncoder = engine(script.toString(), "ffprobe", 30, 1);
        Path input = tmp.resolve("private-name.mkv");
        Path staging = tmp.resolve("hls");
        var probe = new TranscodeEngine.ProbeResult("matroska", "mpeg4", null, 640, 360, 1000L);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
            assertThatIOException().isThrownBy(() -> slowEncoder.transcodeHls(input, staging, probe, 4))
                .withMessageContaining("超时").withMessageNotContaining(tmp.toString()));
        assertThat(staging).doesNotExist();
        assertChildTerminated(marker);
    }

    private Path sleepScript(Path marker) throws Exception {
        Path script = tmp.resolve("slow-command");
        Files.writeString(script, "#!/bin/sh\n[ \"$1\" = --warmup ] && exit 0\n/bin/sleep 10 &\necho $! > '"
            + marker + "'\nwait\n");
        assertThat(script.toFile().setExecutable(true)).isTrue();
        // macOS 可在首次执行新脚本时触发系统评估，先完成该步骤再测一秒超时。
        var warmup = new ProcessBuilder(script.toString(), "--warmup").start();
        try {
            assertThat(warmup.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(warmup.exitValue()).isZero();
        } finally {
            if (warmup.isAlive()) warmup.destroyForcibly();
        }
        return script;
    }

    private void assertChildTerminated(Path marker) throws Exception {
        long pid = Long.parseLong(Files.readString(marker).trim());
        var child = ProcessHandle.of(pid);
        if (child.isPresent()) child.get().onExit().get(2, TimeUnit.SECONDS);
        assertThat(ProcessHandle.of(pid).filter(ProcessHandle::isAlive)).isEmpty();
    }

    private void assertVariant(Path staging, String profile, int height, String audioCodec) throws IOException {
        Path variant = staging.resolve(profile);
        assertThat(Files.readString(variant.resolve("index.m3u8")))
            .contains("#EXT-X-PLAYLIST-TYPE:VOD", "seg_00000.ts", "#EXT-X-ENDLIST");
        var segment = engine.probe(variant.resolve("seg_00000.ts"));
        assertThat(segment.videoCodec()).isEqualTo("h264");
        assertThat(segment.height()).isEqualTo(height);
        assertThat(segment.audioCodec()).isEqualTo(audioCodec);
    }

    private static FfmpegTranscodeEngine engine(String ffmpeg, String ffprobe, long probeTimeout, long encodeTimeout) {
        return new FfmpegTranscodeEngine(new PnasProperties.Stream(ffmpeg, ffprobe, probeTimeout, encodeTimeout,
            7200, 4, true), new ObjectMapper());
    }

    static Path video(Path output, int height, String codec, boolean audio) throws Exception {
        int width = height == 720 ? 1280 : 640;
        var args = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi",
            "-i", "color=c=blue:s=" + width + "x" + height + ":r=24:d=1"));
        if (audio) args.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-c:a", "aac"));
        args.addAll(List.of("-c:v", codec, "-pix_fmt", "yuv420p", output.toString()));
        var process = new ProcessBuilder(args).inheritIO().start();
        try {
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        return output;
    }
}
