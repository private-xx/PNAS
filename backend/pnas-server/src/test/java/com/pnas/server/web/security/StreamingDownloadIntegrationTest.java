package com.pnas.server.web.security;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.UploadService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.media.MediaIngestService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StreamingDownloadIntegrationTest extends AbstractIntegrationTest {
    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired UserService userService;
    @Autowired FilesService files;
    @Autowired UploadService uploads;
    @Autowired FileVersionRepository versions;
    @Autowired MediaIngestService media;
    @Autowired AsyncDispatchProbe asyncProbe;

    @Test
    void zeroByteFileFullDownloadIsEmptyButOk() throws Exception {
        var owner = users.findByUsername("admin").orElseThrow();
        var home = files.ensureUserHome(owner);
        UUID upload = uploads.start(owner, home.getId(), "empty-" + UUID.randomUUID() + ".txt", 0);
        UUID file = uploads.complete(owner.getId(), upload).nodeId();
        String path = "/api/v1/nodes/" + file + "/content";
        try (var client = HttpClient.newHttpClient()) {
            var response = get(client, path, login(client, "admin", "admin-secret"), null);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Length")).contains("0");
            assertThat(response.body()).isEmpty();
            assertAsyncDispatchSucceeded(path);
        }
    }

    @Test
    void repeatedFileAndVideoDownloadsFinishWithoutAsyncErrorsAndKeepRequestAuthorization() throws Exception {
        byte[] file = "PNAS streaming download test file".getBytes(StandardCharsets.UTF_8);
        byte[] video = new byte[4096];
        for (int i = 0; i < video.length; i++) video[i] = (byte) i;
        UUID fileId = upload(".txt", file).nodeId();
        var uploadedVideo = upload(".mp4", video);
        var version = versions.findByNodeIdAndVersionNo(uploadedVideo.nodeId(), uploadedVideo.versionNo()).orElseThrow();
        UUID assetId = media.ingest(uploadedVideo.nodeId(), version.getId()).orElseThrow().assetId();
        var downloads = List.of(new Download("/api/v1/nodes/" + fileId + "/content", file),
            new Download("/api/v1/media/assets/" + assetId + "/content", video));

        String member = "stream-" + UUID.randomUUID().toString().substring(0, 8);
        userService.createMember(member, "Streaming member", "secret123");
        try (var client = HttpClient.newHttpClient()) {
            String ownerCookie = login(client, "admin", "admin-secret");
            String memberCookie = login(client, member, "secret123");
            for (var download : downloads) {
                for (int i = 0; i < 5; i++) {
                    var full = get(client, download.path(), ownerCookie, null);
                    assertThat(full.statusCode()).as(download.path()).isEqualTo(200);
                    assertThat(full.headers().firstValue("Content-Range")).isEmpty();
                    assertThat(full.headers().allValues("X-Content-Type-Options")).containsExactly("nosniff");
                    assertThat(full.headers().allValues("X-Frame-Options")).containsExactly("DENY");
                    assertThat(full.body()).containsExactly(download.content());
                    assertAsyncDispatchSucceeded(download.path());

                    var range = get(client, download.path(), ownerCookie, "bytes=0-15");
                    assertThat(range.statusCode()).as(download.path()).isEqualTo(206);
                    assertThat(range.headers().firstValue("Content-Range"))
                        .contains("bytes 0-15/" + download.content().length);
                    assertThat(range.body()).containsExactly(Arrays.copyOf(download.content(), 16));
                    assertAsyncDispatchSucceeded(download.path());
                }
                assertThat(get(client, download.path(), null, null).statusCode()).isEqualTo(401);
                assertThat(get(client, download.path(), memberCookie, null).statusCode()).isIn(403, 404);
            }
        }
    }

    private UploadService.Completed upload(String extension, byte[] content) throws IOException {
        var owner = users.findByUsername("admin").orElseThrow();
        var home = files.ensureUserHome(owner);
        UUID upload = uploads.start(owner, home.getId(), "stream-" + UUID.randomUUID() + extension, content.length);
        uploads.acceptChunk(owner.getId(), upload, 0, new ByteArrayInputStream(content), Sha256.hex(content));
        return uploads.complete(owner.getId(), upload);
    }

    private String login(HttpClient client, String username, String password) throws IOException, InterruptedException {
        var response = client.send(request("/api/v1/auth/login").header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""
                {"username":"%s","password":"%s"}
                """.formatted(username, password))).build(), HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
    }

    private HttpResponse<byte[]> get(HttpClient client, String path, String cookie, String range)
            throws IOException, InterruptedException {
        var request = request(path);
        if (cookie != null) request.header("Cookie", cookie);
        if (range != null) request.header("Range", range);
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
    }

    private void assertAsyncDispatchSucceeded(String path) throws InterruptedException {
        var result = asyncProbe.results.poll(5, TimeUnit.SECONDS);
        assertThat(result).as("Tomcat ASYNC dispatch for %s", path).isNotNull().isEmpty();
    }

    private record Download(String path, byte[] content) {}

    /** 在 Spring Security 外层观察 ASYNC 分派，避免 HTTP 响应已提交时漏掉服务端异常。 */
    static class AsyncDispatchProbe implements Filter {
        final BlockingQueue<Optional<Throwable>> results = new LinkedBlockingQueue<>();

        @Override
        public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response,
                             jakarta.servlet.FilterChain chain) throws IOException, ServletException {
            try {
                chain.doFilter(request, response);
                results.add(Optional.empty());
            } catch (IOException | ServletException | RuntimeException e) {
                results.add(Optional.of(e));
                throw e;
            }
        }
    }

    @TestConfiguration
    static class ProbeConfiguration {
        @Bean
        AsyncDispatchProbe asyncDispatchProbe() {
            return new AsyncDispatchProbe();
        }

        @Bean
        FilterRegistrationBean<AsyncDispatchProbe> asyncDispatchProbeRegistration(AsyncDispatchProbe probe) {
            var registration = new FilterRegistrationBean<>(probe);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            registration.setDispatcherTypes(DispatcherType.ASYNC);
            return registration;
        }
    }
}
