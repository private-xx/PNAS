package com.pnas.server.stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.common.PnasProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class FfmpegTranscodeEngine implements TranscodeEngine {

    private static final int PROBE_OUTPUT_LIMIT = 4 * 1024 * 1024;
    private static final int STDERR_LIMIT = 4096;
    private static final Set<String> MP4_EXTENSIONS = Set.of("mp4", "m4v", "mov");
    private static final Set<String> AUDIO_CODECS = Set.of("aac", "mp3", "opus", "vorbis");
    private static final Set<String> WEBM_CODECS = Set.of("vp8", "vp9");
    // 仅探测独立视频文件。清单类 demuxer 可继续打开用户指定的其他位置。
    private static final List<String> INPUT_OPTIONS = List.of("-protocol_whitelist", "file",
        "-format_whitelist", "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,avi,mpeg,mpegvideo,mpegts,asf,flv,ogg,mxf,h264,hevc");

    private static final Profile HD = new Profile("720p", "-2:720", 2800, 128);
    private static final Profile SD = new Profile("480p", "-2:480", 1400, 96);
    private static final Profile SOURCE = new Profile("source", "trunc(iw/2)*2:trunc(ih/2)*2", 1000, 96);

    private final PnasProperties.Stream properties;
    private final ObjectMapper json;

    @Autowired
    public FfmpegTranscodeEngine(PnasProperties properties, ObjectMapper json) {
        this(properties.stream(), json);
    }

    FfmpegTranscodeEngine(PnasProperties.Stream properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
    }

    @Override
    public ProbeResult probe(Path inputFile) throws IOException {
        return probe(inputFile, deadline(properties.probeTimeoutSeconds()));
    }

    private ProbeResult probe(Path inputFile, long deadline) throws IOException {
        var command = new ArrayList<>(List.of(properties.ffprobeBin(), "-v", "error", "-print_format", "json",
            "-show_format", "-show_streams"));
        command.addAll(INPUT_OPTIONS);
        command.add(inputFile.toAbsolutePath().toString());
        byte[] result = run(command, "ffprobe", deadline, PROBE_OUTPUT_LIMIT);
        try {
            JsonNode document = json.readTree(result);
            if (document == null || !document.isObject()) throw new Failure("ffprobe 未返回有效的媒体信息");
            JsonNode format = document.path("format");
            JsonNode video = firstStream(document, "video");
            JsonNode audio = firstStream(document, "audio");
            return new ProbeResult(format.path("format_name").asText(null), video.path("codec_name").asText(null),
                audio.path("codec_name").asText(null), positiveInt(video.path("width")), positiveInt(video.path("height")),
                durationMillis(format.path("duration").asText(null)));
        } catch (Failure e) {
            throw e;
        } catch (IOException e) {
            throw new Failure("无法解析 ffprobe 媒体信息");
        }
    }

    @Override
    public boolean isDirectPlayable(ProbeResult probe, String filename) {
        if (probe.formatName() == null || probe.videoCodec() == null || filename == null
            || (probe.audioCodec() != null && !AUDIO_CODECS.contains(probe.audioCodec()))) {
            return false;
        }
        String extension = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        List<String> formats = Arrays.asList(probe.formatName().split(","));
        boolean h264 = probe.videoCodec().equals("h264");
        if (extension.equals("webm")) {
            return formats.contains("webm") && (h264 || WEBM_CODECS.contains(probe.videoCodec()));
        }
        return MP4_EXTENSIONS.contains(extension) && h264 && (formats.contains("mp4") || formats.contains("mov"));
    }

    @Override
    public List<String> transcodeHls(Path inputFile, Path stagingDir, ProbeResult probe, int segmentSeconds)
            throws IOException {
        long deadline = deadline(properties.transcodeTimeoutSeconds());
        try {
            Files.createDirectories(stagingDir);
            var master = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-INDEPENDENT-SEGMENTS\n");
            for (Profile profile : profiles(probe.height())) {
                Path variantDir = Files.createDirectory(stagingDir.resolve(profile.name()));
                encode(inputFile, variantDir, profile, probe.audioCodec() != null, segmentSeconds, deadline);
                List<String> segments = HlsFiles.segments(variantDir.resolve(HlsFiles.INDEX));
                var encoded = probe(variantDir.resolve(segments.getFirst()),
                    Math.min(deadline, deadline(properties.probeTimeoutSeconds())));
                if (encoded.width() == null || encoded.height() == null) throw new Failure("无法确认 HLS 输出尺寸");
                master.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(peakBandwidth(variantDir))
                    .append(",RESOLUTION=").append(encoded.width()).append('x').append(encoded.height())
                    .append('\n').append(profile.name()).append('/').append(HlsFiles.INDEX).append('\n');
            }
            Files.writeString(stagingDir.resolve(HlsFiles.MASTER), master);
            return HlsFiles.validate(stagingDir);
        } catch (Failure e) {
            clearIncompleteOutput(stagingDir, e);
            throw e;
        } catch (IOException | RuntimeException e) {
            var failure = new Failure("无法生成完整的 HLS 输出");
            clearIncompleteOutput(stagingDir, failure);
            throw failure;
        }
    }

    private static void clearIncompleteOutput(Path stagingDir, Failure failure) {
        try {
            FileSystemUtils.deleteRecursively(stagingDir);
        } catch (IOException e) {
            failure.addSuppressed(new Failure("无法清理 HLS 临时输出"));
        }
    }

    private void encode(Path input, Path output, Profile profile, boolean hasAudio, int segmentSeconds, long deadline)
            throws IOException {
        var command = new ArrayList<>(List.of(properties.ffmpegBin(), "-nostdin", "-v", "error"));
        command.addAll(INPUT_OPTIONS);
        command.addAll(List.of("-noautorotate", "-i", input.toAbsolutePath().toString(), "-map", "0:v:0",
            "-vf", "scale=" + profile.scale(), "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
            "-b:v", profile.videoKbps() + "k", "-maxrate", profile.videoKbps() + "k",
            "-bufsize", profile.videoKbps() * 2 + "k", "-sc_threshold", "0",
            "-force_key_frames", "expr:gte(t,n_forced*" + segmentSeconds + ")"));
        if (hasAudio) {
            command.addAll(List.of("-map", "0:a:0", "-c:a", "aac", "-b:a", profile.audioKbps() + "k", "-ac", "2"));
        } else {
            command.add("-an");
        }
        command.addAll(List.of("-f", "hls", "-hls_playlist_type", "vod", "-hls_time", Integer.toString(segmentSeconds),
            "-hls_flags", "independent_segments", "-hls_segment_filename",
            output.resolve("seg_%05d.ts").toAbsolutePath().toString(),
            output.resolve(HlsFiles.INDEX).toAbsolutePath().toString()));
        run(command, "ffmpeg", deadline, 0);
    }

    private static List<Profile> profiles(Integer height) {
        if (height == null || height < 480) return List.of(SOURCE);
        return height < 720 ? List.of(SD) : List.of(HD, SD);
    }

    private static long peakBandwidth(Path variantDir) throws IOException {
        double seconds = 0;
        long peak = 0;
        for (String line : Files.readAllLines(variantDir.resolve(HlsFiles.INDEX))) {
            if (line.startsWith("#EXTINF:")) {
                int comma = line.indexOf(',');
                seconds = Double.parseDouble(line.substring("#EXTINF:".length(), comma));
            } else if (HlsFiles.SEGMENT.matcher(line).matches() && seconds > 0) {
                peak = Math.max(peak, (long) Math.ceil(Files.size(variantDir.resolve(line)) * 8.0 / seconds));
                seconds = 0;
            }
        }
        if (peak <= 0) throw new Failure("无法确认 HLS 输出带宽");
        return peak;
    }

    private static JsonNode firstStream(JsonNode document, String type) {
        for (JsonNode stream : document.path("streams")) {
            if (type.equals(stream.path("codec_type").asText())) return stream;
        }
        return document.path("absent_stream");
    }

    private static Integer positiveInt(JsonNode value) {
        int number = value.asInt();
        return number > 0 ? number : null;
    }

    private static Long durationMillis(String seconds) {
        if (seconds == null) return null;
        try {
            var value = new BigDecimal(seconds);
            return value.signum() < 0 ? null : value.movePointRight(3).setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    private static byte[] run(List<String> command, String tool, long deadline, int outputLimit) throws Failure {
        if (remaining(deadline) <= 0) throw new Failure(tool + " 执行超时");
        Process process;
        try {
            var builder = new ProcessBuilder(command);
            if (outputLimit == 0) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            process = builder.start();
        } catch (IOException | IllegalArgumentException e) {
            throw new Failure("无法启动 " + tool);
        }
        var stdout = drain(process.getInputStream(), outputLimit == 0 ? 0 : outputLimit + 1);
        var stderr = drain(process.getErrorStream(), STDERR_LIMIT);
        var descendants = new HashSet<ProcessHandle>();
        boolean finished = false;
        try {
            process.getOutputStream().close();
            // 退出等待和管道读取共用截止时间，子进程持有管道时同样受限。
            do {
                process.descendants().forEach(descendants::add);
                long wait = Math.min(remaining(deadline), TimeUnit.MILLISECONDS.toNanos(100));
                if (wait == 0) throw new TimeoutException();
                if (process.waitFor(wait, TimeUnit.NANOSECONDS)) break;
            } while (true);
            byte[] output = stdout.get(remaining(deadline), TimeUnit.NANOSECONDS);
            byte[] diagnostics = stderr.get(remaining(deadline), TimeUnit.NANOSECONDS);
            if (descendants.stream().anyMatch(ProcessHandle::isAlive)) throw new Failure(tool + " 遗留子进程");
            finished = true;
            if (process.exitValue() != 0) {
                throw new Failure(tool + " 退出码 " + process.exitValue() + "（stderr 采样 " + diagnostics.length + " 字节）");
            }
            if (output.length > outputLimit) throw new Failure(tool + " 输出超过上限");
            return output;
        } catch (TimeoutException e) {
            throw new Failure(tool + " 执行超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure(tool + " 执行中断");
        } catch (ExecutionException | IOException e) {
            if (e instanceof Failure failure) throw failure;
            throw new Failure("无法读取 " + tool + " 输出");
        } finally {
            if (!finished) {
                process.descendants().forEach(descendants::add);
                descendants.forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                stdout.cancel(true);
                stderr.cancel(true);
            }
        }
    }

    private static FutureTask<byte[]> drain(InputStream pipe, int limit) {
        var drain = new FutureTask<>(() -> {
            try (pipe) {
                byte[] sample = pipe.readNBytes(limit);
                pipe.transferTo(OutputStream.nullOutputStream());
                return sample;
            }
        });
        Thread.startVirtualThread(drain);
        return drain;
    }

    private static long deadline(long seconds) {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    }

    private static long remaining(long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }

    private record Profile(String name, String scale, int videoKbps, int audioKbps) {}

    static final class Failure extends IOException {
        private Failure(String message) {
            super(message);
        }
    }
}
