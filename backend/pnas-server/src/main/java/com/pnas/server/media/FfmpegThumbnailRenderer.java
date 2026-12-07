package com.pnas.server.media;

import com.pnas.server.common.PnasProperties;
import com.pnas.server.media.domain.MediaKind;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 将独立的本地视频或扩展格式图片渲染为单帧 JPEG。 */
@Component
public class FfmpegThumbnailRenderer {

    // 限制为独立媒体 demuxer。MOV 的外部数据引用默认关闭。
    private static final String ISO_BMFF = "mov,mp4,m4a,3gp,3g2,mj2";
    private static final String VIDEO_FORMATS = ISO_BMFF
        + ",matroska,webm,avi,mpeg,mpegvideo,mpegts,asf,flv,ogg,mxf,h264,hevc";
    private static final String IMAGE_FORMATS = ISO_BMFF + ",webp,webp_pipe,image2,image2pipe,avif,heif,heic";

    private final PnasProperties.Stream properties;

    public FfmpegThumbnailRenderer(PnasProperties properties) {
        this.properties = properties.stream();
    }

    public byte[] render(Path inputFile, MediaKind kind, int maxLongEdge) throws IOException {
        if (maxLongEdge < 1) {
            throw new IllegalArgumentException("缩略图长边必须为正数");
        }
        boolean video = kind == MediaKind.VIDEO;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(properties.probeTimeoutSeconds());
        Path output = Files.createTempFile("pnas-ffmpeg-thumb-", ".jpg");
        try {
            int exitCode = renderFrame(inputFile, output, video, video ? 1 : 0, maxLongEdge, deadline);
            if (video && Files.size(output) == 0) {
                exitCode = renderFrame(inputFile, output, true, 0, maxLongEdge, deadline);
            }
            if (exitCode != 0) {
                throw new RenderFailure("ffmpeg 退出码 " + exitCode);
            }
            byte[] jpeg = Files.readAllBytes(output);
            if (jpeg.length <= 2 || jpeg[0] != (byte) 0xff || jpeg[1] != (byte) 0xd8) {
                throw new RenderFailure("ffmpeg 未产出有效 JPEG");
            }
            return jpeg;
        } finally {
            Files.deleteIfExists(output);
        }
    }

    private int renderFrame(Path input, Path output, boolean video, int second, int size, long deadline)
            throws IOException {
        var command = new ArrayList<>(List.of(properties.ffmpegBin(), "-nostdin", "-v", "error", "-y",
            "-protocol_whitelist", "file", "-format_whitelist", video ? VIDEO_FORMATS : IMAGE_FORMATS));
        if (video) {
            command.addAll(List.of("-ss", Integer.toString(second)));
        }
        String ratio = "min(1," + size + "/max(iw,ih))";
        String scale = "scale=w='max(1,round(iw*" + ratio + "))':h='max(1,round(ih*" + ratio + "))'";
        command.addAll(List.of("-i", input.toAbsolutePath().toString(), "-map", video ? "0:V:0" : "0:v:0",
            "-vf", scale, "-frames:v", "1", "-c:v", "mjpeg", "-pix_fmt", "yuvj444p", "-q:v", "4",
            "-f", "image2pipe", output.toAbsolutePath().toString()));
        return run(command, deadline);
    }

    private static int run(List<String> command, long deadline) throws IOException {
        if (System.nanoTime() >= deadline) {
            throw new RenderFailure("ffmpeg 缩略图执行超时");
        }
        Process process;
        try {
            process = new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        } catch (IOException e) {
            throw new RenderFailure("无法启动 ffmpeg");
        }
        var descendants = new HashSet<ProcessHandle>();
        boolean finished = false;
        try {
            process.getOutputStream().close();
            while (true) {
                process.descendants().forEach(descendants::add);
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new RenderFailure("ffmpeg 缩略图执行超时");
                }
                if (process.waitFor(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)) {
                    if (descendants.stream().anyMatch(ProcessHandle::isAlive)) {
                        throw new RenderFailure("ffmpeg 遗留子进程");
                    }
                    finished = true;
                    return process.exitValue();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("ffmpeg 缩略图执行中断");
        } finally {
            if (!finished) {
                process.descendants().forEach(descendants::add);
                descendants.forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    /** 媒体不可解码或 ffmpeg 不可用，可按 SKIPPED 完成任务。 */
    public static final class RenderFailure extends IOException {
        private RenderFailure(String message) {
            super(message);
        }
    }
}
