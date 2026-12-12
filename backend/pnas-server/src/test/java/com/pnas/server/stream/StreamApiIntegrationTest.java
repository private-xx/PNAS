package com.pnas.server.stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.GcTestSupport;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.DerivedStore;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.UploadService;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.GroupService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.iam.domain.User;
import com.pnas.server.job.JobService;
import com.pnas.server.stream.domain.TranscodeAsset;
import com.pnas.server.stream.domain.TranscodeStatus;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"spring.flyway.default-schema=gc_stream", "spring.datasource.hikari.schema=gc_stream"})
class StreamApiIntegrationTest extends GcTestSupport {
    @Override protected String schema() { return "gc_stream"; }

    private static final String STREAM = "/api/v1/stream";
    private static final String PLAYLIST_TYPE = "application/vnd.apple.mpegurl";

    @TempDir Path tmp;
    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired UserService userService;
    @Autowired FilesService files;
    @Autowired UploadService uploads;
    @Autowired JobService jobs;
    @Autowired MaintenanceLock maintenance;
    @Autowired StreamController controller;
    @SpyBean TranscodeEngine engine;
    @Autowired TranscodeAssetRepository assets;
    @Autowired FileVersionRepository versions;
    @Autowired DerivedStore derived;
    @Autowired PnasProperties properties;
    @Autowired JdbcTemplate jdbc;
    @Autowired AclService acls;
    @Autowired GroupService groups;
    @Autowired StreamService stream;
    @Autowired StreamTicketService tickets;
    @Autowired TransactionTemplate tx;

    private boolean blockedOnLock() {
        return jdbc.queryForObject("""
            select exists(select 1 from pg_locks where locktype='advisory' and not granted
                and pg_backend_pid() = any(pg_blocking_pids(pid)))
            """, Boolean.class);
    }

    private void assertProtected() {
        var exclusive = maintenance.tryExclusive();
        try {
            assertThat(exclusive).isEmpty();
        } finally {
            exclusive.ifPresent(MaintenanceLock.Lease::close);
        }
    }

    @Test
    void playsDirectMp4WithRangeAndCanForceHls() throws Exception {
        Auth admin = login("admin", "admin-secret");
        byte[] mp4 = Files.readAllBytes(FfmpegTranscodeEngineTest.video(tmp.resolve("clip.mp4"), 360, "libx264", true));
        UUID node = upload(admin, home(admin), "direct-" + UUID.randomUUID() + ".mp4", mp4);

        var pending = ticket(admin, node);
        assertThat(pending.get("transcodeStatus").asText()).isEqualTo("PENDING");
        assertThat(pending.get("mode").asText()).isEqualTo("TRANSCODING");
        ticket(admin, node);
        assertThat(jobCount(node)).isEqualTo(1);
        drainDueJobs(jobs);
        var ready = ticket(admin, node);
        assertThat(ready.get("mode").asText()).isEqualTo("DIRECT");
        assertThat(ready.get("videoCodec").asText()).isEqualTo("h264");
        assertThat(ready.get("audioCodec").asText()).isEqualTo("aac");
        assertThat(ready.get("hlsUrl").isNull()).isTrue();

        var response = download(ready.get("directUrl").asText(), "bytes=3-9");
        assertThat(response.statusCode()).isEqualTo(206);
        assertThat(response.headers().firstValue(HttpHeaders.ACCEPT_RANGES)).contains("bytes");
        assertThat(response.headers().firstValue(HttpHeaders.CONTENT_RANGE)).contains("bytes 3-9/" + mp4.length);
        assertThat(response.headers().firstValue(HttpHeaders.CONTENT_DISPOSITION)).contains("inline");
        assertThat(response.headers().firstValue(HttpHeaders.CONTENT_TYPE)).contains("video/mp4");
        assertThat(response.body()).containsExactly(Arrays.copyOfRange(mp4, 3, 10));

        UUID job = UUID.fromString(body(auth(admin, post(path(node, "/transcode")))
            .andExpect(status().isAccepted())).get("jobId").asText());
        auth(admin, post(path(node, "/transcode"))).andExpect(status().isAccepted())
            .andExpect(jsonPath("$.jobId").value(job.toString()));
        drainDueJobs(jobs);
        auth(admin, get(path(node, "/status"))).andExpect(status().isOk())
            .andExpect(jsonPath("$.transcodeStatus").value("READY"));
        assertThat(jdbc.queryForList("select action from audit_events where resource_id = ?", String.class, node.toString()))
            .contains("STREAM_TRANSCODE_TRIGGER", "STREAM_TRANSCODE_FINISH");
    }

    @Test
    void publishesAndServesCompleteTicketedHlsWithUntouchedDiskPlaylists() throws Exception {
        Auth admin = login("admin", "admin-secret");
        UUID node = mkv(admin, 720);
        String sha = versions.findTopByNodeIdOrderByVersionNoDesc(node).orElseThrow().getManifestSha256();
        String publication = "stream.transcode.publish:" + sha;
        doAnswer(call -> {
            assertProtected();
            return call.callRealMethod();
        }).when(engine).transcodeHls(any(), any(), any(), anyInt());
        var initial = ticket(admin, node);
        assertThat(initial.get("transcodeStatus").asText()).isEqualTo("PENDING");
        assertThat(initial.get("hlsUrl").isNull()).isTrue();
        // 另一个事务占住发布锁；确认转码确实等在这里，源端仍然不能回收。
        var worker = tx.execute(status -> {
            assets.lock(publication);
            var running = CompletableFuture.supplyAsync(() -> drainDueJobs(jobs));
            await().pollInSameThread().atMost(Duration.ofSeconds(15)).until(this::blockedOnLock);
            assertProtected();
            return running;
        });
        worker.get(15, TimeUnit.SECONDS);
        verify(engine).transcodeHls(any(), any(), any(), anyInt());
        maintenance.tryExclusive().orElseThrow().close();

        auth(admin, get(path(node, "/status"))).andExpect(status().isOk())
            .andExpect(jsonPath("$.transcodeStatus").value("READY"))
            .andExpect(jsonPath("$.profiles[0]").value("720p")).andExpect(jsonPath("$.profiles[1]").value("480p"));
        var playback = ticket(admin, node);
        String token = playback.get("ticket").asText();
        assertThat(playback.get("mode").asText()).isEqualTo("HLS");
        String master = playlist(playback.get("hlsUrl").asText(), token);
        assertThat(master).contains("720p/index.m3u8?ticket=" + token, "480p/index.m3u8?ticket=" + token);

        String variant = playlist(path(node, "/" + uriLine(master)), token);
        assertThat(variant).contains("seg_00000.ts?ticket=" + token, "#EXT-X-ENDLIST");
        var response = controller.segment(node, "720p", "seg_00000.ts", token);
        maintenance.tryExclusive().orElseThrow().close(); // 尚未执行回调，不应打开文件或持锁。
        assertThatThrownBy(() -> response.getBody().writeTo(new OutputStream() {
            @Override public void write(int b) throws IOException {
                assertProtected();
                throw new IOException("播放中断");
            }
        })).isInstanceOf(IOException.class).hasMessage("播放中断");
        maintenance.tryExclusive().orElseThrow().close();
        var segment = download(path(node, "/720p/" + uriLine(variant)), null);
        assertThat(segment.statusCode()).isEqualTo(200);
        assertThat(segment.headers().firstValue(HttpHeaders.CONTENT_TYPE)).contains("video/mp2t");
        assertThat(segment.headers().firstValue(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        byte[] bytes = segment.body();
        assertThat(bytes).isNotEmpty();
        assertThat(bytes[0]).isEqualTo((byte) 0x47);

        Path published = derived.transcodeDir(versions.findTopByNodeIdOrderByVersionNoDesc(node)
            .orElseThrow().getManifestSha256());
        assertThat(Files.readString(published.resolve("master.m3u8"))).contains("720p/index.m3u8").doesNotContain("ticket=");
        assertThat(Files.readString(published.resolve("720p/index.m3u8"))).doesNotContain("ticket=");
        try (var siblings = Files.list(published.getParent())) {
            assertThat(siblings.map(p -> p.getFileName().toString()).toList()).noneMatch(p -> p.startsWith(".hls-"));
        }
        assertThat(jdbc.queryForObject("select count(*) from stream_tickets where token_hash = ?", Integer.class,
            Sha256.hex(token.getBytes(StandardCharsets.UTF_8)))).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deferredSegmentRejectsReplacedPublicationEvenAtSameLength(boolean sameLength) throws Exception {
        Auth admin = login("admin", "admin-secret");
        UUID node = upload(admin, home(admin), UUID.randomUUID() + ".mkv",
            UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        var version = versions.findTopByNodeIdOrderByVersionNoDesc(node).orElseThrow();
        var asset = new TranscodeAsset(version.getId(), node, version.getManifestSha256());
        asset.updateStatus(TranscodeStatus.READY, List.of("source"), null);
        assets.save(asset);
        String token = tickets.issue(admin.principal(), node).ticket();
        Path bundle = derived.transcodeDir(version.getManifestSha256());
        Path part = bundle.resolve("source/seg_00000.ts");
        Files.createDirectories(part.getParent());
        Files.write(part, new byte[]{1, 2, 3});
        var modified = Files.getLastModifiedTime(part);
        var response = controller.segment(node, "source", "seg_00000.ts", token);
        assertThat(response.getHeaders().getContentLength()).isEqualTo(3);
        maintenance.tryExclusive().orElseThrow().close();

        byte[] replacement = sameLength ? new byte[]{4, 5, 6} : new byte[]{4, 5, 6, 7};
        var output = new ByteArrayOutputStream();
        // 同哈希发布锁必须保护首读的核验和打开；发布完成后不能用新文件兑现旧响应。
        var write = tx.execute(status -> {
            assets.lock(TranscodeService.publicationLock(version.getManifestSha256()));
            var pending = CompletableFuture.runAsync(() -> {
                try {
                    response.getBody().writeTo(output);
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            });
            await().pollInSameThread().atMost(Duration.ofSeconds(5)).until(() -> pending.isDone() || blockedOnLock());
            assertThat(pending.isDone()).isFalse();
            assertProtected();
            try {
                Files.move(bundle, bundle.resolveSibling(".hls-old-" + node));
                Files.createDirectories(part.getParent());
                Files.write(part, replacement);
                Files.setLastModifiedTime(part, modified);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return pending;
        });
        assertThatThrownBy(() -> write.get(5, TimeUnit.SECONDS)).cause().isInstanceOf(IOException.class);
        assertThat(output.size()).isZero();
        maintenance.tryExclusive().orElseThrow().close();
        var current = controller.segment(node, "source", "seg_00000.ts", token);
        current.getBody().writeTo(output);
        assertThat(output.toByteArray()).containsExactly(replacement);
        maintenance.tryExclusive().orElseThrow().close();

        // 已经首读则必须继续使用同一文件句柄，不因路径重新发布而拼接两代数据。
        try (var input = stream.segment(token, node, "source", "seg_00000.ts").stream()) {
            assertThat(input.read()).isEqualTo(4);
            Files.move(part, part.resolveSibling("previous.ts"));
            Files.write(part, new byte[]{7, 8, 9});
            assertThat(input.readAllBytes()).containsExactly(Arrays.copyOfRange(replacement, 1, replacement.length));
            assertProtected();
        }
        maintenance.tryExclusive().orElseThrow().close();
    }

    @Test
    void rechecksTicketBindingExpiryAccountAndAclOnEveryPlaybackRoute() throws Exception {
        Auth admin = login("admin", "admin-secret");
        String username = "play-" + UUID.randomUUID().toString().substring(0, 8);
        userService.createMember(username, "Playback member", "secret123");
        Auth member = login(username, "secret123");
        UUID node = mkv(admin, 360);
        UUID other = upload(admin, home(admin), UUID.randomUUID() + ".mp4", new byte[]{42});
        auth(member, post(STREAM + "/ticket").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(Map.of("nodeId", node)))).andExpect(status().isNotFound());
        acl(admin, member, node, "r");
        String token = ticket(member, node).get("ticket").asText();
        drainDueJobs(jobs);

        List<String> routes = List.of("/direct", "/master.m3u8", "/source/index.m3u8", "/source/seg_00000.ts");
        for (String route : routes) {
            mvc.perform(get(path(node, route))).andExpect(status().isUnauthorized());
            mvc.perform(get(path(node, route)).param("ticket", "a".repeat(43))).andExpect(status().isUnauthorized());
            mvc.perform(get(path(other, route)).param("ticket", token)).andExpect(status().isUnauthorized());
        }
        mvc.perform(get(path(node, "/master.m3u8")).param("ticket", token)).andExpect(status().isOk());
        mvc.perform(get(path(node, "/unknown/index.m3u8")).param("ticket", token)).andExpect(status().isNotFound());
        mvc.perform(get(path(node, "/source/..evil.ts")).param("ticket", token)).andExpect(status().isNotFound());

        int traversalStatus = mvc.perform(get(URI.create(path(node, "/source/%2e%2e%2fseg_00000.ts?ticket=" + token))))
            .andReturn().getResponse().getStatus();
        assertThat(traversalStatus).isIn(400, 404);

        jdbc.update("update stream_tickets set expires_at = now() - interval '1 second' where node_id = ?", node);
        for (String route : routes) {
            mvc.perform(get(path(node, route)).param("ticket", token)).andExpect(status().isUnauthorized());
        }
        String current = ticket(member, node).get("ticket").asText();
        assertThat(jdbc.queryForObject("select count(*) from stream_tickets where node_id = ?", Integer.class, node))
            .isEqualTo(1);
        auth(admin, put("/api/v1/nodes/" + node + "/acl").contentType(MediaType.APPLICATION_JSON).content("[]"))
            .andExpect(status().isOk());
        for (String route : routes) {
            mvc.perform(get(path(node, route)).param("ticket", current)).andExpect(status().isNotFound());
        }
        acl(admin, member, node, "r");
        jdbc.update("update users set status = 'DISABLED' where id = ?", member.user().getId());
        mvc.perform(get(path(node, "/master.m3u8")).param("ticket", current)).andExpect(status().isUnauthorized());

        String adminTicket = ticket(admin, node).get("ticket").asText();
        files.trash(admin.principal(), node);
        mvc.perform(get(path(node, "/master.m3u8")).param("ticket", adminTicket)).andExpect(status().isNotFound());
    }

    @Test
    void revokedShareStopsPlayback() throws Exception {
        Auth admin = login("admin", "admin-secret");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        var user = userService.createMember("view-" + suffix, "观众", "secret123");
        Auth viewer = login(user.getUsername(), "secret123");
        var group = groups.create("view-" + suffix);
        groups.addMember(group.id(), user.getId());
        var parent = files.createDir(admin.principal(), home(admin), "private-" + suffix);
        var shared = files.createDir(admin.principal(), parent.id(), "shared");
        var groupRead = new AclService.EntryDto("GROUP", group.id(), "r", true);
        var personal = new AclService.EntryDto("USER", user.getId(), "r", true);
        acls.setAcl(admin.principal(), shared.id(), List.of(groupRead));
        UUID node = upload(admin, shared.id(), "clip.mkv", Files.readAllBytes(
            FfmpegTranscodeEngineTest.video(tmp.resolve("clip.mkv"), 360, "mpeg4", false)));
        String token = ticket(viewer, node).get("ticket").asText();
        drainDueJobs(jobs);
        assertPlayback(node, token, 200);
        groups.removeMember(group.id(), user.getId());
        assertPlayback(node, token, 404);

        groups.addMember(group.id(), user.getId());
        acls.setAcl(admin.principal(), shared.id(), List.of(groupRead, personal));
        groups.removeMember(group.id(), user.getId());
        assertPlayback(node, token, 200);
        acls.setAcl(admin.principal(), shared.id(), List.of());
        assertPlayback(node, token, 404);
        acls.setAcl(admin.principal(), shared.id(), List.of(personal));
        assertPlayback(node, token, 200);
        files.trash(admin.principal(), parent.id());
        assertPlayback(node, token, 404);
    }

    private void assertPlayback(UUID node, String token, int status) throws Exception {
        for (String route : List.of("/direct", "/master.m3u8", "/source/index.m3u8", "/source/seg_00000.ts")) {
            var response = download(path(node, route) + "?ticket=" + token, null);
            assertThat(response.statusCode()).as(route).isEqualTo(status);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void inFlightIssueCannotOutliveRoleChangeOrDisableAndReenable(boolean changeRole) throws Exception {
        UUID admin = users.findByUsername("admin").orElseThrow().getId();
        var user = userService.createMember("race-" + UUID.randomUUID().toString().substring(0, 8), "观众", "secret123");
        var viewer = login(user.getUsername(), "secret123");
        UUID node = upload(viewer, home(viewer), "clip.mp4", new byte[]{42});
        UUID session = jdbc.queryForObject("select id from http_sessions where user_id = ?", UUID.class, user.getId());
        var me = new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), session);

        // 管理事务已撤销凭证但未提交；等待独立签发事务在数据库中实际排队，再释放用户行锁。
        var issue = tx.execute(status -> {
            if (changeRole) {
                userService.update(admin, user.getId(), null, User.Role.ADMIN);
            } else {
                userService.updateStatus(admin, user.getId(), User.Status.DISABLED);
                userService.updateStatus(admin, user.getId(), User.Status.ACTIVE);
            }
            var pid = new CompletableFuture<Integer>();
            var result = CompletableFuture.supplyAsync(() -> tx.execute(other -> {
                pid.complete(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                return stream.issueTicket(me, node, false);
            }));
            int issuer = pid.orTimeout(5, TimeUnit.SECONDS).join();
            await().pollInSameThread().atMost(Duration.ofSeconds(5)).until(() -> result.isDone() || jdbc.queryForObject(
                "select pg_backend_pid() = any(pg_blocking_pids(?))", Boolean.class, issuer));
            return result;
        });
        assertThatThrownBy(() -> issue.get(5, TimeUnit.SECONDS)).cause()
            .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
        // 内部签发也不能用已撤销的真实会话补签，即使此时用户再次处于启用状态。
        assertThatThrownBy(() -> tickets.issue(me, node))
            .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThat(jdbc.queryForObject("select count(*) from stream_tickets where user_id = ?", Integer.class,
            user.getId())).isZero();
        assertThat(jobCount(node)).isZero();
    }

    @Test
    void recordsFailedProbeWithoutLeavingSourceOrQueuingDuplicateRetry() throws Exception {
        Auth admin = login("admin", "admin-secret");
        UUID node = upload(admin, home(admin), UUID.randomUUID() + ".mkv", new byte[]{42});
        ticket(admin, node);
        UUID jobId = jdbc.queryForObject(
            "select id from jobs where type = 'stream.transcode' and payload ->> 'nodeId' = ?", UUID.class, node.toString());
        try {
            drainDueJobs(jobs);
            auth(admin, get(path(node, "/status"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.transcodeStatus").value("FAILED"))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.startsWith("ffprobe 退出码")));
            var version = versions.findTopByNodeIdOrderByVersionNoDesc(node).orElseThrow();
            assertThat(derived.transcodeDir(version.getManifestSha256())).doesNotExist();
            try (var files = Files.list(properties.dataDir().resolve("tmp"))) {
                assertThat(files.map(file -> file.getFileName().toString()).toList())
                    .noneMatch(name -> name.startsWith("stream-source-"));
            }
            assertThat(ticket(admin, node).get("transcodeStatus").asText()).isEqualTo("PENDING");
            assertThat(jobCount(node)).isEqualTo(1);
            assertThat(jobs.get(jobId).orElseThrow().getState()).isEqualTo("FAILED");
        } finally {
            jobs.cancel(jobId);
        }
    }

    @Test
    void noIndependentCollectorBypassesTheGracePeriod() throws Exception {
        Auth admin = login("admin", "admin-secret");
        UUID node = mkv(admin, 360);
        ticket(admin, node);
        drainDueJobs(jobs);
        var version = versions.findTopByNodeIdOrderByVersionNoDesc(node).orElseThrow();
        Path bundle = derived.transcodeDir(version.getManifestSha256());
        assertThat(bundle.resolve("master.m3u8")).exists();
        enableGc();
        gc(true);
        org.mockito.Mockito.when(clock.instant()).thenReturn(START.plusSeconds(86400));
        gc(false);
        assertThat(bundle.resolve("master.m3u8")).exists();
        versions.deleteById(version.getId());
        gc(false);
        assertThat(TranscodeService.class.getDeclaredMethods())
            .noneMatch(method -> method.isAnnotationPresent(org.springframework.scheduling.annotation.Scheduled.class));
        assertThat(bundle.resolve("master.m3u8")).exists();
        org.mockito.Mockito.when(clock.instant()).thenReturn(START.plusSeconds(172800));
        gc(false);
        assertThat(bundle).doesNotExist();
    }

    @Test
    void keepsSessionAndCsrfRequirementsForControlEndpoints() throws Exception {
        Auth admin = login("admin", "admin-secret");
        UUID id = UUID.randomUUID();
        mvc.perform(post(STREAM + "/ticket")).andExpect(status().isUnauthorized());
        mvc.perform(get(path(id, "/status"))).andExpect(status().isUnauthorized());
        mvc.perform(post(path(id, "/transcode"))).andExpect(status().isUnauthorized());
        mvc.perform(get(STREAM + "/progress/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(post(STREAM + "/ticket").cookie(admin.cookie())).andExpect(status().isForbidden());
        mvc.perform(post(path(id, "/transcode")).cookie(admin.cookie())).andExpect(status().isForbidden());
    }

    private String playlist(String url, String token) throws Exception {
        var response = mvc.perform(get(URI.create(url))).andExpect(status().isOk())
            .andExpect(content().contentType(PLAYLIST_TYPE)).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andReturn().getResponse().getContentAsString();
        assertThat(response).startsWith("#EXTM3U").contains("?ticket=" + token);
        return response;
    }

    private HttpResponse<byte[]> download(String url, String range) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + url)).timeout(Duration.ofSeconds(5));
        if (range != null) request.header(HttpHeaders.RANGE, range);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    private static String uriLine(String playlist) {
        return playlist.lines().filter(line -> !line.isBlank() && !line.startsWith("#")).findFirst().orElseThrow();
    }

    private JsonNode ticket(Auth auth, UUID node) throws Exception {
        return body(auth(auth, post(STREAM + "/ticket").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(Map.of("nodeId", node)))).andExpect(status().isOk()));
    }

    private void acl(Auth admin, Auth member, UUID node, String perms) throws Exception {
        auth(admin, put("/api/v1/nodes/" + node + "/acl").contentType(MediaType.APPLICATION_JSON).content(
            json.writeValueAsBytes(List.of(Map.of("principalType", "USER", "principalId", member.user().getId(),
                "perms", perms, "inherit", true))))).andExpect(status().isOk());
    }

    private int jobCount(UUID node) {
        return jdbc.queryForObject("select count(*) from jobs where type = 'stream.transcode' and payload ->> 'nodeId' = ?",
            Integer.class, node.toString());
    }

    private UUID mkv(Auth admin, int height) throws Exception {
        byte[] bytes = Files.readAllBytes(FfmpegTranscodeEngineTest.video(tmp.resolve("clip.mkv"), height, "mpeg4", false));
        return upload(admin, home(admin), UUID.randomUUID() + ".mkv", bytes);
    }

    private UUID home(Auth owner) {
        return files.ensureUserHome(owner.user()).getId();
    }

    private UUID upload(Auth owner, UUID parent, String filename, byte[] bytes) {
        UUID upload = uploads.start(owner.user(), parent, filename, bytes.length);
        uploads.acceptChunk(owner.user().getId(), upload, 0, new ByteArrayInputStream(bytes), Sha256.hex(bytes));
        return uploads.complete(owner.user().getId(), upload).nodeId();
    }

    private record Auth(User user, Cookie cookie, String csrf) {
        SessionPrincipal principal() {
            return new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), null);
        }
    }

    private Auth login(String username, String password) throws Exception {
        var response = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
            .andExpect(status().isOk()).andReturn().getResponse();
        return new Auth(users.findByUsername(username).orElseThrow(), response.getCookie("PNAS_SESSION"),
            response.getHeader("X-CSRF-Token"));
    }

    private ResultActions auth(Auth auth, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.cookie(auth.cookie()).header("X-CSRF", auth.csrf()));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private static String path(UUID node, String suffix) {
        return STREAM + "/" + node + suffix;
    }
}
