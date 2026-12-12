package com.pnas.server.web.security;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.NodesController;
import com.pnas.server.files.UploadService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.media.MediaIngestService;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StreamingDownloadIntegrationTest extends AbstractIntegrationTest {
    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired UserService userService;
    @Autowired FilesService files;
    @Autowired UploadService uploads;
    @SpyBean FileVersionRepository versions;
    @SpyBean BlobStore blobs;
    @Autowired NodesController controller;
    @Autowired HikariDataSource dataSource;
    @Autowired MediaIngestService media;
    @Autowired AsyncDispatchProbe asyncProbe;

    @Test
    void slowDownloadPinsOneVersionAndReleasesConnectionBeforeWriting() throws Exception {
        var owner = users.findByUsername("admin").orElseThrow();
        var me = new SessionPrincipal(owner.getId(), owner.getUsername(), owner.getRole(), UUID.randomUUID());
        UUID home = files.ensureUserHome(owner).getId();
        String name = "slow-" + UUID.randomUUID();
        byte[] data = {1, 2, 3, 4};
        UUID first = uploads.start(owner, home, name, data.length);
        uploads.acceptChunk(owner.getId(), first, 0, new ByteArrayInputStream(data), Sha256.hex(data));
        UUID file = uploads.complete(owner.getId(), first).nodeId();
        UUID pending = uploads.start(owner, home, name, 0);
        var opening = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        // 选版已完成，但尚未读出任何字节；在此期间将当前版本替换成空文件。
        doAnswer(invocation -> {
            opening.countDown();
            assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(blobs).open(Sha256.hex(data));
        var output = new ByteArrayOutputStream();
        clearInvocations(versions);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var slow = pool.submit(() -> {
                var response = controller.content(me, file, "bytes=1-");
                response.getBody().writeTo(output);
                return response.getHeaders();
            });
            try {
                assertThat(opening.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
                verify(versions, times(1)).findTopByNodeIdOrderByVersionNoDesc(file);
                assertThat(uploads.complete(owner.getId(), pending).versionNo()).isEqualTo(2);
            } finally {
                resume.countDown();
            }
            var headers = slow.get(10, TimeUnit.SECONDS);
            assertThat(headers.getFirst("Content-Range")).isEqualTo("bytes 1-3/4");
            assertThat(headers.getContentLength()).isEqualTo(3);
            assertThat(output.toByteArray()).containsExactly(2, 3, 4);
        }
    }

    @Test
    void cancelledDownloadOnlyOpensOnReadAndClosesOnWriteFailure() throws Exception {
        var owner = users.findByUsername("admin").orElseThrow();
        var me = new SessionPrincipal(owner.getId(), owner.getUsername(), owner.getRole(), UUID.randomUUID());
        byte[] data = {8, 9};
        UUID file = upload(".bin", data).nodeId();
        String hash = Sha256.hex(data);
        InputStream input = spy(new ByteArrayInputStream(data));
        doReturn(input).when(blobs).open(hash);
        var response = controller.content(me, file, null);
        verify(blobs, never()).open(hash);
        var disconnected = new OutputStream() {
            @Override public void write(int b) throws IOException { throw new IOException("下载中断"); }
        };
        assertThatThrownBy(() -> response.getBody().writeTo(disconnected)).isInstanceOf(IOException.class);
        verify(input).close();
    }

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
            new Download("/api/v1/nodes/" + fileId + "/versions/1/content", file),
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
