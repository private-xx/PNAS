package com.pnas.server.media;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.UploadService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.job.JobService;
import com.pnas.server.job.domain.Job;
import com.pnas.server.media.domain.ThumbStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
@TestPropertySource(properties = "pnas.stream.ffmpeg-thumbnails-enabled=true")
class FfmpegThumbnailIntegrationTest extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired PnasProperties properties;
    @Autowired UploadService uploads;
    @Autowired FilesService files;
    @Autowired FileVersionRepository versions;
    @Autowired MediaAssetRepository assets;
    @Autowired JobService jobs;
    @Autowired UserRepository users;
    @TempDir Path tmp;

    private String cookie;

    @BeforeEach
    void login() throws Exception {
        var response = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"username":"admin","password":"admin-secret"}
                    """))
            .andExpect(status().isOk()).andReturn().getResponse();
        cookie = response.getHeader("Set-Cookie").split(";")[0];
    }

    @Test
    void videoThumbnailsUseTheFrameAtOneSecond() throws Exception {
        Path video = tmp.resolve("two-seconds.mp4");
        runFfmpeg("-f", "lavfi", "-i", "color=c=red:s=640x360:r=10:d=2",
            "-vf", "drawbox=c=blue:t=fill:enable='gte(t,1)'",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", video.toString());
        UUID asset = uploadAndRunJobs("mp4", Files.readAllBytes(video), ThumbStatus.READY);

        for (int size : List.of(256, 512)) {
            var image = assertJpeg(asset, size, size, size * 9 / 16);
            var color = new Color(image.getRGB(image.getWidth() / 2, image.getHeight() / 2));
            assertThat(color.getBlue()).isGreaterThan(200);
            assertThat(color.getRed()).isLessThan(30);
        }
    }

    @Test
    void shortVideoFallsBackToTheFirstFrameWithoutUpscaling() throws Exception {
        Path video = tmp.resolve("short.mp4");
        runFfmpeg("-f", "lavfi", "-i", "color=c=red:s=120x180:r=10:d=0.3",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", video.toString());
        UUID asset = uploadAndRunJobs("mp4", Files.readAllBytes(video), ThumbStatus.READY);

        for (int size : List.of(256, 512)) {
            var image = assertJpeg(asset, size, 120, 180);
            assertThat(new Color(image.getRGB(60, 90)).getRed()).isGreaterThan(200);
        }
    }

    @Test
    void webpThumbnailIsReadableAtBothSizes() throws Exception {
        // 真 WebP 样本也可在只有 WebP 解码器的 FFmpeg 构建上测试。
        byte[] webp;
        try (var fixture = getClass().getResourceAsStream("fixtures/thumbnail.webp")) {
            webp = fixture.readAllBytes();
        }
        UUID asset = uploadAndRunJobs("webp", webp, ThumbStatus.READY);

        assertJpeg(asset, 256, 256, 125);
        assertJpeg(asset, 512, 321, 157);
    }

    @ParameterizedTest
    @CsvSource({"mp4, VIDEO", "heic, IMAGE"})
    void undecodableMediaCompletesAllJobsAsSuccessAndReturns404(String extension, String kind) throws Exception {
        UUID asset = uploadAndRunJobs(extension, new byte[2048], ThumbStatus.SKIPPED);

        mvc.perform(get("/api/v1/media/assets/{id}", asset).header("Cookie", cookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.kind").value(kind))
            .andExpect(jsonPath("$.thumbStatus").value("SKIPPED"));
        for (int size : List.of(256, 512)) {
            mvc.perform(get("/api/v1/media/assets/{id}/thumb", asset)
                    .param("size", Integer.toString(size)).header("Cookie", cookie))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("thumb_unsupported"));
        }
    }

    private UUID uploadAndRunJobs(String extension, byte[] bytes, ThumbStatus expectedStatus) {
        var admin = users.findByUsername("admin").orElseThrow();
        var home = files.ensureUserHome(admin);
        UUID uploadId = uploads.start(admin, home.getId(), "ffmpeg-" + UUID.randomUUID() + "." + extension, bytes.length);
        uploads.acceptChunk(admin.getId(), uploadId, 0, new ByteArrayInputStream(bytes), Sha256.hex(bytes));
        var uploaded = uploads.complete(admin.getId(), uploadId);
        UUID versionId = versions.findTopByNodeIdOrderByVersionNoDesc(uploaded.nodeId()).orElseThrow().getId();

        drainDueJobs(jobs);
        var versionJobs = jobs.list(null).stream()
            .filter(job -> versionId.toString().equals(job.getPayload().get("versionId")))
            .filter(job -> List.of("media.scan", "media.thumb").contains(job.getType()))
            .toList();
        assertThat(versionJobs).extracting(Job::getType)
            .containsExactlyInAnyOrder("media.scan", "media.thumb", "media.thumb");
        assertThat(versionJobs).allSatisfy(job -> assertThat(job.getState()).as(job.getType()).isEqualTo(Job.SUCCESS));
        var scan = versionJobs.stream().filter(job -> job.getType().equals("media.scan")).findFirst().orElseThrow();
        assertThat(scan.getResult()).containsEntry("thumbStatus", "PENDING");
        var thumbs = versionJobs.stream().filter(job -> job.getType().equals("media.thumb")).toList();
        assertThat(thumbs).extracting(job -> job.getPayload().get("size")).containsExactlyInAnyOrder(256, 512);
        if (expectedStatus == ThumbStatus.SKIPPED) {
            assertThat(thumbs).allSatisfy(job ->
                assertThat(job.getResult()).isEqualTo(Map.of("generated", false, "skipped", true)));
        }
        var asset = assets.findByFileVersionId(versionId).orElseThrow();
        assertThat(asset.getThumbStatus()).isEqualTo(expectedStatus);
        return asset.getId();
    }

    private BufferedImage assertJpeg(UUID asset, int size, int width, int height) throws Exception {
        byte[] bytes = mvc.perform(get("/api/v1/media/assets/{id}/thumb", asset)
                .param("size", Integer.toString(size)).header("Cookie", cookie))
            .andExpect(status().isOk()).andExpect(content().contentType(MediaType.IMAGE_JPEG))
            .andReturn().getResponse().getContentAsByteArray();
        assertThat(bytes).startsWith(0xff, 0xd8);
        var image = ImageIO.read(new ByteArrayInputStream(bytes));
        assertThat(image).isNotNull();
        assertThat(image.getWidth()).isEqualTo(width);
        assertThat(image.getHeight()).isEqualTo(height);
        return image;
    }

    private void runFfmpeg(String... args) throws Exception {
        var command = new ArrayList<>(List.of(properties.stream().ffmpegBin(), "-nostdin", "-v", "error"));
        command.addAll(Arrays.asList(args));
        var process = new ProcessBuilder(command).inheritIO().start();
        try {
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
