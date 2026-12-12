package com.pnas.server.stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.GcTestSupport;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.UploadService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.iam.domain.User;
import com.pnas.server.job.JobRepository;
import com.pnas.server.job.JobService;
import com.pnas.server.media.testfixtures.TestImages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@AutoConfigureMockMvc
@SpringBootTest(properties = {"spring.flyway.default-schema=gc_library", "spring.datasource.hikari.schema=gc_library"})
class LibraryApiIntegrationTest extends GcTestSupport {
    @Override protected String schema() { return "gc_library"; }

    private static final String LIBRARIES = "/api/v1/libraries";
    private static final String PROGRESS = "/api/v1/stream/progress/";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired UserService userService;
    @Autowired FilesService files;
    @Autowired UploadService uploads;
    @Autowired JobService jobs;
    @Autowired LibraryService libraries;
    @Autowired JobRepository jobRepository;
    @Autowired JdbcTemplate jdbc;

    @Test
    void onlyAdminCanManageLibrariesAndCreationValidatesNameAndRoot() throws Exception {
        Auth admin = admin();
        Auth member = member();
        UUID root = dir(admin, files.ensureUserHome(admin.user()).getId());
        UUID file = upload(admin, root, "clip.mp4", new byte[]{1});
        UUID trashed = dir(admin, root);
        UUID underTrash = dir(admin, trashed);
        files.trash(admin.principal(), trashed);

        String name = "library-" + root;
        var valid = Map.of("name", name, "rootNodeId", root, "type", "MOVIE");
        request(member, post(LIBRARIES), valid).andExpect(status().isForbidden());
        request(admin, post(LIBRARIES), Map.of("rootNodeId", root, "type", "MOVIE"))
            .andExpect(status().isBadRequest());
        request(admin, post(LIBRARIES), Map.of("name", " ", "rootNodeId", root, "type", "MOVIE"))
            .andExpect(status().isBadRequest());
        request(admin, post(LIBRARIES), Map.of("name", name, "rootNodeId", file, "type", "MOVIE"))
            .andExpect(status().isBadRequest());
        request(admin, post(LIBRARIES), Map.of("name", name, "rootNodeId", underTrash, "type", "MOVIE"))
            .andExpect(status().isBadRequest());
        request(admin, post(LIBRARIES), Map.of("name", name, "rootNodeId", UUID.randomUUID(), "type", "MOVIE"))
            .andExpect(status().isNotFound());
        String library = body(request(admin, post(LIBRARIES), valid).andExpect(status().isCreated())).get("id").asText();
        request(admin, post(LIBRARIES), valid).andExpect(status().isConflict());
        request(member, patch(LIBRARIES + "/" + library), Map.of("name", "无权修改"))
            .andExpect(status().isForbidden());
        request(member, delete(LIBRARIES + "/" + library), null).andExpect(status().isForbidden());
        request(admin, patch(LIBRARIES + "/" + library), Map.of("name", "renamed-" + root))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.rootNodeId").value(root.toString()))
            .andExpect(jsonPath("$.name").value("renamed-" + root));
        request(admin, delete(LIBRARIES + "/" + library), null).andExpect(status().isNoContent());
        request(admin, get(LIBRARIES + "/" + library + "/items"), null).andExpect(status().isNotFound());

        assertThat(auditActions(library)).containsExactlyInAnyOrder("LIBRARY_CREATE", "LIBRARY_UPDATE", "LIBRARY_DELETE");
    }

    @Test
    void scansRecursivelyFiltersByTypeAndCleansTrashedSubtrees() throws Exception {
        Auth admin = admin();
        UUID root = dir(admin, files.ensureUserHome(admin.user()).getId());
        UUID folder = dir(admin, root);
        upload(admin, folder, "Inception.2010.1080p.mp4", new byte[]{1});
        upload(admin, root, "cover.jpg", TestImages.plainJpeg(32, 24));
        upload(admin, root, "readme.txt", new byte[]{1});
        String movie = create(admin, root, "MOVIE");
        String photo = create(admin, root, "PHOTO");
        scan(admin, movie);
        scan(admin, photo);

        request(admin, get(movie + "/items").param("q", "CEPT"), null)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].title").value("Inception"))
            .andExpect(jsonPath("$[0].releaseYear").value(2010));
        request(admin, get(photo + "/items"), null)
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));

        String id = body(request(admin, get(movie + "/items"), null)).get(0).get("id").asText();
        files.trash(admin.principal(), folder);
        request(admin, get(movie + "/items/" + id), null).andExpect(status().isNotFound());
        request(admin, get(movie + "/items"), null)
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        runQueuedScan(movie);

        assertThat(jdbc.queryForObject("select count(*) from library_items where id = ?", Integer.class,
            UUID.fromString(id))).isZero();
        assertThat(auditActions(movie.substring(movie.lastIndexOf('/') + 1)))
            .contains("LIBRARY_SCAN_TRIGGER", "LIBRARY_SCAN_FINISH");
    }

    @ParameterizedTest
    @ValueSource(strings = {"文件", "父目录", "库根", "库上级"})
    void manualPosterSurvivesGcAndRestore(String level) throws Exception {
        Auth admin = admin();
        UUID ancestor = dir(admin, null);
        UUID root = dir(admin, ancestor);
        UUID parent = dir(admin, root);
        UUID file = upload(admin, parent, "Film.mp4", new byte[]{1});
        String library = create(admin, root, "MOVIE");
        UUID libraryId = UUID.fromString(library.substring(LIBRARIES.length() + 1));
        scan(admin, library);
        String item = item(admin, library, "Film");
        String itemId = item.substring(item.lastIndexOf('/') + 1);
        request(admin, patch(item), Map.of("title", "保留标题", "overview", "保留简介"))
            .andExpect(status().isOk());
        String poster = item + "/poster";
        poster(admin, poster, TestImages.plainJpeg(40, 20)).andExpect(status().isOk());
        String sha = Sha256.hex(request(admin, get(poster), null).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());

        UUID selected = Map.of("文件", file, "父目录", parent, "库根", root, "库上级", ancestor).get(level);
        files.trash(admin.principal(), selected);
        assertThat(libraries.scan(libraryId)).containsEntry("removed", 0).containsEntry("scanned", 0);
        runQueuedScan(library);
        request(admin, get(item), null).andExpect(status().isNotFound());
        request(admin, get(poster), null).andExpect(status().isNotFound());
        var wall = request(admin, get(library + "/items"), null);
        var list = request(admin, get(LIBRARIES), null).andExpect(status().isOk());
        String selector = "$[?(@.id == '%s')]".formatted(libraryId);
        if (selected.equals(ancestor) || selected.equals(root)) {
            wall.andExpect(status().isNotFound());
            list.andExpect(jsonPath(selector).isEmpty());
        } else {
            wall.andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
            list.andExpect(jsonPath(selector + ".itemCount").value(org.hamcrest.Matchers.contains(0)));
        }

        enableGc();
        gc(true);
        org.mockito.Mockito.when(clock.instant()).thenReturn(START.plusSeconds(86400));
        gc(false);
        assertThat(jdbc.queryForList("select sha from gc_candidates where kind='POSTER' and sha=?", sha)).isEmpty();
        files.restore(admin.principal(), selected);
        runQueuedScan(library);
        var restored = body(request(admin, get(library + "/items"), null).andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))).get(0);
        String restoredItemId = restored.get("id").asText();
        assertThat(restoredItemId).isEqualTo(itemId);
        assertThat(restored.get("title").asText()).isEqualTo("保留标题");
        assertThat(restored.get("overview").asText()).isEqualTo("保留简介");
        assertThat(restored.get("posterSha").asText()).isEqualTo(sha);
        assertThat(Sha256.hex(request(admin, get(poster), null).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray())).isEqualTo(sha);
    }

    @Test
    void publishingExistingPosterImmediatelyInvalidatesCandidate() throws Exception {
        Auth admin = admin();
        UUID root = dir(admin, null);
        upload(admin, root, "电影.mp4", new byte[]{1});
        String library = create(admin, root, "MOVIE");
        scan(admin, library);
        String item = item(admin, library, "电影");
        String poster = item + "/poster";
        byte[] jpeg = TestImages.plainJpeg(53, 21);
        poster(admin, poster, jpeg).andExpect(status().isOk());
        String sha = Sha256.hex(request(admin, get(poster), null).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());
        jdbc.update("update library_items set poster_sha=null where id=?",
            UUID.fromString(item.substring(item.lastIndexOf('/') + 1)));
        gc(true);
        assertThat(jdbc.queryForList("select sha from gc_candidates where kind='POSTER' and sha=?", sha)).hasSize(1);
        poster(admin, poster, jpeg).andExpect(status().isOk());
        assertThat(jdbc.queryForList("select sha from gc_candidates where kind='POSTER' and sha=?", sha)).isEmpty();
    }

    @Test
    void manualItemSurvivesRepeatedRestoreNameConflicts() throws Exception {
        Auth admin = admin();
        UUID root = dir(admin, null);
        String name = "Film.mp4";
        UUID file = upload(admin, root, name, new byte[]{1});
        String library = create(admin, root, "MOVIE");
        scan(admin, library);
        String item = item(admin, library, "Film");
        var original = body(request(admin, patch(item), Map.of("title", "原片", "overview", "人工简介"))
            .andExpect(status().isOk()));
        String poster = item + "/poster";
        poster(admin, poster, TestImages.plainJpeg(40, 20)).andExpect(status().isOk());
        String sha = Sha256.hex(request(admin, get(poster), null).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());

        for (int round = 1; round <= 2; round++) {
            files.trash(admin.principal(), file);
            runQueuedScan(library);
            upload(admin, root, name, new byte[]{2});
            // 第二轮连默认恢复名也占用，原文件应得到叠加的编号后缀。
            if (round == 2) upload(admin, root, name + " (restored)", new byte[]{3});
            name += round == 1 ? " (restored)" : " (restored 2)";
            assertThat(files.restore(admin.principal(), file).name()).isEqualTo(name);
            runQueuedScan(library);
            var restored = body(request(admin, get(item), null).andExpect(status().isOk()));
            assertThat(restored.get("id")).isEqualTo(original.get("id"));
            assertThat(restored.get("nodeId").asText()).isEqualTo(file.toString());
            assertThat(restored.get("title").asText()).isEqualTo("原片");
            assertThat(restored.get("overview").asText()).isEqualTo("人工简介");
            assertThat(restored.get("posterSha").asText()).isEqualTo(sha);
            assertThat(Sha256.hex(request(admin, get(poster), null).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray())).isEqualTo(sha);
        }
    }

    @Test
    void manualOnlyAndPosterOnlyStayInTrashButNotOutsideLibraryScope() throws Exception {
        Auth admin = admin();
        UUID root = dir(admin, null);
        UUID parent = dir(admin, root);
        upload(admin, parent, "Title.mp4", new byte[]{1});
        upload(admin, parent, "Poster.mp4", new byte[]{2});
        String library = create(admin, root, "MOVIE");
        UUID libraryId = UUID.fromString(library.substring(LIBRARIES.length() + 1));
        scan(admin, library);
        request(admin, patch(item(admin, library, "Title")), Map.of("title", "仅改标题"))
            .andExpect(status().isOk());
        poster(admin, item(admin, library, "Poster") + "/poster", TestImages.plainJpeg(40, 20))
            .andExpect(status().isOk());
        // 旧数据可能仅有海报引用，没有人工覆盖标记。
        jdbc.update("update library_items set manual_override=false where library_id=? and poster_sha is not null",
            libraryId);
        files.trash(admin.principal(), parent);
        assertThat(libraries.scan(libraryId)).containsEntry("removed", 0);
        request(admin, patch(library), Map.of("rootNodeId", dir(admin, null))).andExpect(status().isOk());
        assertThat(libraries.scan(libraryId)).containsEntry("removed", 2);
    }

    private void runQueuedScan(String library) {
        var pending = jdbc.queryForList("""
            select id from jobs where type='library.scan' and state='QUEUED' and payload->>'libraryId'=?
            """, UUID.class, library.substring(LIBRARIES.length() + 1));
        assertThat(pending).as("提交后应有且仅有一个刷新任务").hasSize(1);
        UUID queued = pending.getFirst();
        jobs.forceRun(queued);
        assertThat(jobs.get(queued).orElseThrow().getState()).isEqualTo("SUCCESS");
    }

    @Test
    void concurrentScanTriggersAllowOneJobAndRejectQueuedAndRunningDuplicates() throws Exception {
        Auth admin = admin();
        String library = create(admin, dir(admin, files.ensureUserHome(admin.user()).getId()), "TV");
        Auth member = member();
        request(member, post(library + "/scan"), null).andExpect(status().isForbidden());
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        MockHttpServletResponse first;
        MockHttpServletResponse second;
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = threads.submit(() -> concurrentTrigger(admin, library, ready, start));
            var two = threads.submit(() -> concurrentTrigger(admin, library, ready, start));
            boolean bothReady = ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertThat(bothReady).isTrue();
            first = one.get(10, TimeUnit.SECONDS);
            second = two.get(10, TimeUnit.SECONDS);
        }
        assertThat(List.of(first.getStatus(), second.getStatus())).containsExactlyInAnyOrder(202, 409);
        var accepted = first.getStatus() == 202 ? first : second;
        UUID job = UUID.fromString(json.readTree(accepted.getContentAsByteArray()).get("jobId").asText());
        request(admin, post(library + "/scan"), null).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("conflict"));
        assertThat(jobRepository.claimDue(job, 0, Instant.now())).isEqualTo(1);
        request(admin, post(library + "/scan"), null).andExpect(status().isConflict());
        jobs.forceRun(job);
        assertThat(jobs.get(job).orElseThrow().getState()).isEqualTo("SUCCESS");
    }

    @Test
    void manualMetadataAndPosterSurviveRescanAndPosterUsesContentEtag() throws Exception {
        Auth admin = admin();
        UUID root = dir(admin, files.ensureUserHome(admin.user()).getId());
        UUID node = upload(admin, root, "Show.Name.s02e10.mp4", new byte[]{1});
        String library = create(admin, root, "TV");
        scan(admin, library);
        var initial = body(request(admin, get(library + "/items"), null)).get(0);
        assertThat(initial.get("title").asText()).isEqualTo("Show Name");
        assertThat(initial.get("seasonNo").asInt()).isEqualTo(2);
        assertThat(initial.get("episodeNo").asInt()).isEqualTo(10);
        String item = library + "/items/" + initial.get("id").asText();
        String poster = item + "/poster";

        request(admin, get(poster), null).andExpect(status().isNotFound());
        request(admin, put(poster), null).andExpect(status().isBadRequest());
        request(admin, put(poster).contentType(MediaType.TEXT_PLAIN).content("invalid image"), null)
            .andExpect(status().isUnsupportedMediaType());
        poster(admin, poster, new byte[0]).andExpect(status().isBadRequest());
        poster(admin, poster, new byte[]{1, 2, 3}).andExpect(status().isBadRequest());
        poster(admin, poster, new byte[5 * 1024 * 1024 + 1]).andExpect(status().isBadRequest());
        request(admin, patch(item), Map.of("title", "人工标题", "releaseYear", 2024, "overview", "剧情",
                "seasonNo", 7, "episodeNo", 22))
            .andExpect(status().isOk()).andExpect(jsonPath("$.manualOverride").value(true));
        request(admin, patch(item), json.readTree("{\"releaseYear\":null}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.releaseYear").isEmpty())
            .andExpect(jsonPath("$.seasonNo").value(7)).andExpect(jsonPath("$.overview").value("剧情"));
        request(admin, put(poster).contentType(MediaType.IMAGE_JPEG).content(TestImages.plainJpeg(32, 24)), null)
            .andExpect(status().isOk());
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(960, 480, BufferedImage.TYPE_INT_ARGB), "png", png);
        request(admin, put(poster).contentType(MediaType.IMAGE_PNG).content(png.toByteArray()), null)
            .andExpect(status().isOk());
        files.rename(admin.principal(), node, "Renamed.s03e01.mp4");
        // 改名提交后已自动排队，不再重复启动手动扫描。
        request(admin, post(library + "/scan"), null).andExpect(status().isConflict());
        runQueuedScan(library);

        request(admin, get(item), null).andExpect(status().isOk())
            .andExpect(jsonPath("$.title").value("人工标题"))
            .andExpect(jsonPath("$.seasonNo").value(7)).andExpect(jsonPath("$.episodeNo").value(22))
            .andExpect(jsonPath("$.overview").value("剧情")).andExpect(jsonPath("$.posterSha").isNotEmpty());
        var jpeg = request(admin, get(poster), null).andExpect(status().isOk())
            .andExpect(content().contentType(MediaType.IMAGE_JPEG)).andReturn().getResponse();
        byte[] bytes = jpeg.getContentAsByteArray();
        var image = ImageIO.read(new ByteArrayInputStream(bytes));
        assertThat(image.getWidth()).isEqualTo(800);
        assertThat(image.getHeight()).isEqualTo(400);
        String etag = "\"" + Sha256.hex(bytes) + "\"";
        assertThat(jpeg.getHeader("ETag")).isEqualTo(etag);
        request(admin, get(poster).header("If-None-Match", etag), null)
            .andExpect(status().isNotModified()).andExpect(header().string("ETag", etag))
            .andExpect(content().bytes(new byte[0]));
        assertThat(auditActions(initial.get("id").asText())).contains("LIBRARY_ITEM_UPDATE");
    }

    @Test
    void libraryAndItemAclApplyToCountsSearchDetailsAndPosters() throws Exception {
        Auth admin = admin();
        Auth member = member();
        UUID root = dir(admin, files.ensureUserHome(admin.user()).getId());
        UUID visible = upload(admin, root, "Visible.mp4", new byte[]{1});
        UUID hidden = upload(admin, root, "Hidden.mp4", new byte[]{2});
        String library = create(admin, root, "MOVIE");
        scan(admin, library);
        String visibleItem = item(admin, library, "Visible");
        String hiddenItem = item(admin, library, "Hidden");
        poster(admin, visibleItem + "/poster", TestImages.plainJpeg(40, 20)).andExpect(status().isOk());
        poster(admin, hiddenItem + "/poster", TestImages.plainJpeg(40, 20)).andExpect(status().isOk());
        String etag = request(admin, get(hiddenItem + "/poster"), null).andReturn().getResponse().getHeader("ETag");

        request(member, get(LIBRARIES), null).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        request(member, get(library + "/items"), null).andExpect(status().isNotFound());
        request(member, get(visibleItem), null).andExpect(status().isNotFound());

        acl(admin, root, member, "r");
        acl(admin, hidden, member, "-");
        acl(admin, visible, member, "r");
        request(member, get(LIBRARIES), null)
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].itemCount").value(1));
        request(member, get(library + "/items").param("q", "hidden"), null)
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        request(member, get(visibleItem), null).andExpect(status().isOk());
        request(member, get(hiddenItem), null).andExpect(status().isNotFound());
        request(member, get(visibleItem + "/poster"), null).andExpect(status().isOk());
        request(member, get(hiddenItem + "/poster").header("If-None-Match", etag), null)
            .andExpect(status().isNotFound());
        poster(member, visibleItem + "/poster", TestImages.plainJpeg(40, 20)).andExpect(status().isForbidden());
        request(member, patch(visibleItem), Map.of("title", "无权修改")).andExpect(status().isForbidden());
    }

    @Test
    void playbackProgressIsUpsertedPerUserAndReturnedWithLatestVersionSummary() throws Exception {
        Auth admin = admin();
        Auth member = member();
        UUID root = dir(admin, files.ensureUserHome(admin.user()).getId());
        UUID node = upload(admin, root, "Resume.mp4", new byte[]{1});
        String library = create(admin, root, "MOVIE");
        scan(admin, library);
        String progress = PROGRESS + node;

        request(member, get(progress), null).andExpect(status().isNotFound());
        request(member, put(progress), Map.of("positionSec", 2)).andExpect(status().isNotFound());
        request(admin, get(PROGRESS + root), null).andExpect(status().isNotFound());
        request(admin, get(progress), null).andExpect(status().isOk())
            .andExpect(jsonPath("$.positionSec").value(0)).andExpect(jsonPath("$.durationSec").isEmpty())
            .andExpect(jsonPath("$.completed").value(false));
        request(admin, put(progress), Map.of()).andExpect(status().isBadRequest());
        request(admin, put(progress), Map.of("positionSec", -1)).andExpect(status().isBadRequest());
        request(admin, put(progress), Map.of("positionSec", 1, "durationSec", -1)).andExpect(status().isBadRequest());
        request(admin, put(progress), Map.of("positionSec", "NaN")).andExpect(status().isBadRequest());

        acl(admin, root, member, "r");
        request(admin, put(progress), Map.of("positionSec", 10, "durationSec", 90))
            .andExpect(status().isOk());
        request(admin, put(progress), Map.of("positionSec", 90, "durationSec", 90, "completed", true))
            .andExpect(status().isOk()).andExpect(jsonPath("$.completed").value(true));
        request(member, get(progress), null).andExpect(status().isOk()).andExpect(jsonPath("$.positionSec").value(0));
        request(member, put(progress), Map.of("positionSec", 5)).andExpect(status().isOk());

        jdbc.update("""
            insert into media_assets (id, file_version_id, node_id, taken_at, taken_at_source, kind,
                                      duration_ms, thumb_status, indexed_at)
            select gen_random_uuid(), id, node_id, now(), 'MTIME', 'VIDEO', 69000, 'READY', now()
            from file_versions where node_id = ?
            """, node);
        request(admin, get(library + "/items"), null).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].hasThumb").value(true))
            .andExpect(jsonPath("$[0].durationMs").value(69000));

        jdbc.update("""
            insert into transcode_assets (file_version_id, node_id, version_sha, status, duration_ms)
            select id, node_id, manifest_sha256, 'DIRECT', 90000 from file_versions where node_id = ?
            """, node);
        request(admin, get(library + "/items"), null).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].progress.positionSec").value(90))
            .andExpect(jsonPath("$[0].progress.completed").value(true))
            .andExpect(jsonPath("$[0].durationMs").value(90000))
            .andExpect(jsonPath("$[0].transcodeStatus").value("DIRECT"));
        request(member, get(library + "/items"), null).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].progress.positionSec").value(5))
            .andExpect(jsonPath("$[0].progress.completed").value(false));

        assertThat(upload(admin, root, "Resume.mp4", new byte[]{2})).isEqualTo(node);
        request(admin, get(library + "/items"), null).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].transcodeStatus").isEmpty())
            .andExpect(jsonPath("$[0].durationMs").isEmpty())
            .andExpect(jsonPath("$[0].hasThumb").value(false));
    }

    private record Auth(User user, String cookie, String csrf) {
        SessionPrincipal principal() {
            return new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), null);
        }
    }

    private Auth admin() throws Exception {
        return login(users.findByUsername("admin").orElseThrow(), "admin-secret");
    }

    private Auth member() throws Exception {
        String username = "stream-" + UUID.randomUUID().toString().substring(0, 8);
        userService.createMember(username, "Library member", "secret123");
        return login(users.findByUsername(username).orElseThrow(), "secret123");
    }

    private Auth login(User user, String password) throws Exception {
        var response = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", user.getUsername(), "password", password))))
            .andExpect(status().isOk()).andReturn().getResponse();
        return new Auth(user, response.getHeader("Set-Cookie").split(";")[0], response.getHeader("X-CSRF-Token"));
    }

    private ResultActions request(Auth auth, MockHttpServletRequestBuilder request, Object data) throws Exception {
        if (data != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(data));
        }
        return mvc.perform(request.header("Cookie", auth.cookie()).header("X-CSRF", auth.csrf()));
    }

    private ResultActions poster(Auth auth, String path, byte[] bytes) throws Exception {
        return request(auth, put(path).contentType(MediaType.APPLICATION_OCTET_STREAM).content(bytes), null);
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private UUID dir(Auth admin, UUID parent) {
        return files.createDir(admin.principal(), parent, "dir-" + UUID.randomUUID()).id();
    }

    private UUID upload(Auth admin, UUID parent, String name, byte[] bytes) {
        UUID id = uploads.start(admin.user(), parent, name, bytes.length);
        uploads.acceptChunk(admin.user().getId(), id, 0, new ByteArrayInputStream(bytes), Sha256.hex(bytes));
        return uploads.complete(admin.user().getId(), id).nodeId();
    }

    private String create(Auth admin, UUID root, String type) throws Exception {
        var result = request(admin, post(LIBRARIES), Map.of(
            "name", type + "-" + root, "rootNodeId", root, "type", type)).andExpect(status().isCreated());
        return LIBRARIES + "/" + body(result).get("id").asText();
    }

    private void scan(Auth admin, String library) throws Exception {
        UUID job = UUID.fromString(body(request(admin, post(library + "/scan"), null)
            .andExpect(status().isAccepted())).get("jobId").asText());
        jobs.forceRun(job);
        assertThat(jobs.get(job).orElseThrow().getState()).isEqualTo("SUCCESS");
    }

    private String item(Auth auth, String library, String title) throws Exception {
        var items = body(request(auth, get(library + "/items").param("q", title), null).andExpect(status().isOk()));
        return library + "/items/" + items.get(0).get("id").asText();
    }

    private void acl(Auth admin, UUID node, Auth member, String perms) throws Exception {
        request(admin, put("/api/v1/nodes/" + node + "/acl"),
            List.of(Map.of("principalType", "USER", "principalId", member.user().getId(), "perms", perms, "inherit", true)))
            .andExpect(status().isOk());
    }

    private List<String> auditActions(String resource) {
        return jdbc.queryForList("select action from audit_events where resource_id = ?", String.class, resource);
    }

    private MockHttpServletResponse concurrentTrigger(Auth auth, String library, CountDownLatch ready, CountDownLatch start)
            throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("并发扫描请求未同时就绪");
        }
        return request(auth, post(library + "/scan"), null).andReturn().getResponse();
    }
}
