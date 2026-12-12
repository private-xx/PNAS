package com.pnas.server.media;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.FilesService;
import com.pnas.server.files.UploadService;
import com.pnas.server.files.VersionService;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.GroupService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.UserService;
import com.pnas.server.iam.domain.User;
import com.pnas.server.media.MediaTimelineService.PeriodCount;
import com.pnas.server.media.MediaTimelineService.TimelineItem;
import com.pnas.server.media.MediaTimelineService.YearMonths;
import com.pnas.server.media.domain.MediaKind;
import com.pnas.server.media.testfixtures.TestImages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 时间线可见性/游标/桶的集成测试。
 *
 * <p>除 ADMIN 作用域用例外,每个用例都用**新建成员**做数据隔离:测试库在整个 JVM 内共享,
 * admin 的 home 里会有其它测试类留下的媒体,全局断言(如"总共几条")会被污染。成员名随机,
 * 数据只属于它自己;ADMIN 用例只断言"包含/不包含"指定 assetId,并使用 2037 年时间戳,
 * 保证在 ADMIN 全量时间线的前 200 条内。</p>
 */
class MediaTimelineServiceTest extends AbstractIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired MediaTimelineService timeline;
    @Autowired MediaIngestService ingest;
    @Autowired UploadService uploads;
    @Autowired FilesService files;
    @Autowired FileVersionRepository versions;
    @Autowired VersionService downloads;
    @Autowired UserService userService;
    @Autowired UserRepository users;
    @Autowired AclService acls;
    @Autowired GroupService groupService;

    private TimeZone originalZone;

    /**
     * EXIF 墙钟按 JVM 默认时区解释;宿主默认 UTC 时"本地月桶"用例会退化成 UTC 进 UTC 出。
     * 钉死 Asia/Shanghai 后,2026-06-01T00:30 的 EXIF 必须落成 2026-05-31T16:30Z。
     * (PostgreSQL 会话时区在测试基类里同样固定为 Asia/Shanghai,两端语义一致。)
     */
    @BeforeEach
    void pinTimezone() {
        originalZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
    }

    @AfterEach
    void restoreTimezone() {
        TimeZone.setDefault(originalZone);
    }

    private SessionPrincipal principal(User u) {
        return new SessionPrincipal(u.getId(), u.getUsername(), u.getRole(), UUID.randomUUID());
    }

    private User newMember() {
        return userService.createMember("tl-" + UUID.randomUUID().toString().substring(0, 8),
            "TL", "secret123");
    }

    private record Photo(UUID nodeId, UUID assetId) {}

    /** 走真实上传 + 入库流程造出一张带 EXIF 的照片(默认传到 owner 的 home)。 */
    private Photo uploadPhoto(User owner, String localDateTime) throws Exception {
        return uploadPhoto(owner, files.ensureUserHome(owner).getId(), localDateTime);
    }

    /** 同上,但上传到指定目录(用于目录子树剪枝用例)。 */
    private Photo uploadPhoto(User owner, UUID parentId, String localDateTime) throws Exception {
        byte[] jpeg = TestImages.jpegWithExif(LocalDateTime.parse(localDateTime), 1.0, 2.0, 1, 200, 150);
        String name = "tl-" + UUID.randomUUID() + ".jpg";
        UUID uploadId = uploads.start(owner, parentId, name, jpeg.length);
        uploads.acceptChunk(owner.getId(), uploadId, 0, new ByteArrayInputStream(jpeg), Sha256.hex(jpeg));
        var done = uploads.complete(owner.getId(), uploadId);
        UUID versionId = versions.findTopByNodeIdOrderByVersionNoDesc(done.nodeId())
            .orElseThrow().getId();
        var result = ingest.ingest(done.nodeId(), versionId).orElseThrow();
        return new Photo(done.nodeId(), result.assetId());
    }

    @Test
    void timelineIsOrderedByTakenAtDescAndScopedToOwner() throws Exception {
        var owner = newMember();
        var older = uploadPhoto(owner, "2026-01-15T08:00:00");
        var newer = uploadPhoto(owner, "2026-03-20T08:00:00");

        var items = timeline.timeline(principal(owner), null, 50, null);

        assertThat(items).extracting(TimelineItem::assetId)
            .containsExactly(newer.assetId(), older.assetId());
        assertThat(items.get(0).takenAt()).isAfter(items.get(1).takenAt());
        assertThat(items.get(0).name()).startsWith("tl-").endsWith(".jpg");
        assertThat(items.get(0).sizeBytes()).isGreaterThan(0);
        assertThat(timeline.timeline(principal(owner), null, 50, MediaKind.VIDEO)).isEmpty();
    }

    @Test
    void otherUserCannotSeeOrReadOthersMedia() throws Exception {
        var owner = newMember();
        var photo = uploadPhoto(owner, "2026-02-02T08:00:00");
        var stranger = newMember();
        files.ensureUserHome(stranger); // 有 home 但无任何授权:时间线必须为空

        assertThat(timeline.timeline(principal(stranger), null, 50, null)).isEmpty();

        // 尚未创建 home、未加入任何组的成员默认没有可见媒体。
        var homeless = newMember();
        assertThat(timeline.timeline(principal(homeless), null, 50, null)).isEmpty();
        assertThat(timeline.albumsDates(principal(homeless))).isEmpty();

        assertThatThrownBy(() -> timeline.requireReadable(principal(stranger), photo.assetId()))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("不存在");
    }

    @Test
    void trashedMediaDisappearsFromTimelineAndRead() throws Exception {
        var owner = newMember();
        var kept = uploadPhoto(owner, "2026-04-01T08:00:00");
        var trashed = uploadPhoto(owner, "2026-04-02T08:00:00");

        files.trash(principal(owner), trashed.nodeId());

        var items = timeline.timeline(principal(owner), null, 200, null);
        assertThat(items).extracting(TimelineItem::assetId).contains(kept.assetId());
        assertThat(items).extracting(TimelineItem::nodeId).doesNotContain(trashed.nodeId());
        assertThatThrownBy(() -> timeline.requireReadable(principal(owner), trashed.assetId()))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("不存在");
    }

    @Test
    void downloadRechecksReadAndVersionBeforeParsingRange() throws Exception {
        var owner = newMember();
        var reader = principal(newMember());
        var home = files.ensureUserHome(owner);
        var photo = uploadPhoto(owner, "2026-04-10T08:00:00");
        setUserAcl(principal(owner), home.getId(), reader, "r", true);
        var asset = timeline.requireReadable(reader, photo.assetId());
        UUID expected = asset.getFileVersionId();

        // 模拟索引检查后、选版前发生撤权或追加版本。即使清单完全相同，也不能沿用旧 ID。
        acls.setAcl(principal(owner), home.getId(), List.of());
        assertThatThrownBy(() -> downloads.downloadCurrent(reader, photo.nodeId(), expected, null))
            .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        setUserAcl(principal(owner), home.getId(), reader, "r", true);
        var item = timeline.timeline(reader, null, 1, null).getFirst();
        try (var in = files.openVersion(expected)) {
            byte[] same = in.readAllBytes();
            var upload = uploads.start(owner, home.getId(), item.name(), same.length);
            uploads.acceptChunk(owner.getId(), upload, 0, new ByteArrayInputStream(same), Sha256.hex(same));
            assertThat(uploads.complete(owner.getId(), upload).nodeId()).isEqualTo(photo.nodeId());
        }
        assertThatThrownBy(() -> downloads.downloadCurrent(reader, photo.nodeId(), expected, "bytes=999999-"))
            .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void skipsStaleAssetsBeforeFirstPageCursorAndCounts() throws Exception {
        var owner = newMember();
        var me = principal(owner);
        var firstStale = uploadPhoto(owner, "2026-04-10T08:00:00");
        var first = uploadPhoto(owner, "2026-03-10T08:00:00");
        var nextStale = uploadPhoto(owner, "2026-02-10T08:00:00");
        var next = uploadPhoto(owner, "2026-01-10T08:00:00");
        var home = files.ensureUserHome(owner);
        for (var item : timeline.timeline(me, null, 4, null)) {
            if (!item.nodeId().equals(firstStale.nodeId()) && !item.nodeId().equals(nextStale.nodeId())) continue;
            byte[] bytes = {42};
            var upload = uploads.start(owner, home.getId(), item.name(), bytes.length);
            uploads.acceptChunk(owner.getId(), upload, 0, new ByteArrayInputStream(bytes), Sha256.hex(bytes));
            assertThat(uploads.complete(owner.getId(), upload).nodeId()).isEqualTo(item.nodeId());
        }

        var page = timeline.timeline(me, null, 1, MediaKind.IMAGE);
        assertThat(page).extracting(TimelineItem::assetId).containsExactly(first.assetId());
        String cursor = page.getFirst().takenAt() + "|" + first.assetId();
        assertThat(timeline.timeline(me, cursor, 1, MediaKind.IMAGE)).extracting(TimelineItem::assetId)
            .containsExactly(next.assetId());
        var counts = List.of(new PeriodCount("2026-03", 1), new PeriodCount("2026-01", 1));
        assertThat(timeline.buckets(me, 2026, MediaKind.IMAGE)).isEqualTo(counts);
        assertThat(timeline.albumsDates(me)).containsExactly(new YearMonths(2026, counts));
        assertUnreadable(me, firstStale);
        assertUnreadable(me, nextStale);
    }

    @Test
    void cursorPaginationWalksAllItemsWithoutOverlap() throws Exception {
        var owner = newMember();
        var first = uploadPhoto(owner, "2026-01-10T08:00:00");
        var middle = uploadPhoto(owner, "2026-02-10T08:00:00");
        var last = uploadPhoto(owner, "2026-03-10T08:00:00");

        var page1 = timeline.timeline(principal(owner), null, 2, MediaKind.IMAGE);
        assertThat(page1).extracting(TimelineItem::assetId)
            .containsExactly(last.assetId(), middle.assetId());

        var cursor = page1.get(1).takenAt() + "|" + page1.get(1).assetId();
        var page2 = timeline.timeline(principal(owner), cursor, 2, MediaKind.IMAGE);
        assertThat(page2).extracting(TimelineItem::assetId).containsExactly(first.assetId());

        var all = page1.stream().map(TimelineItem::assetId)
            .collect(java.util.stream.Collectors.toSet());
        page2.forEach(i -> all.add(i.assetId()));
        assertThat(all).containsExactlyInAnyOrder(first.assetId(), middle.assetId(), last.assetId());

        // limit 下限钳制为 1;非法游标是 400 而不是 500
        assertThat(timeline.timeline(principal(owner), null, 0, MediaKind.IMAGE)).hasSize(1);
        assertThatThrownBy(() -> timeline.timeline(principal(owner), "not-a-cursor", 10, null))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("cursor");
    }

    @Test
    void cursorWithIdenticalTakenAtUsesIdTieBreakWithoutDuplicates() throws Exception {
        var owner = newMember();
        var first = uploadPhoto(owner, "2026-12-12T08:00:00");
        var second = uploadPhoto(owner, "2026-12-12T08:00:00");

        var page1 = timeline.timeline(principal(owner), null, 1, MediaKind.IMAGE);
        assertThat(page1).hasSize(1);
        var cursor = page1.get(0).takenAt() + "|" + page1.get(0).assetId();
        var page2 = timeline.timeline(principal(owner), cursor, 1, MediaKind.IMAGE);

        // 同一 taken_at 的两条必须由 id 做平局裁决:不重复、不跳过
        assertThat(page2).hasSize(1);
        assertThat(page2.get(0).takenAt()).isEqualTo(page1.get(0).takenAt());
        assertThat(List.of(page1.get(0).assetId(), page2.get(0).assetId()))
            .containsExactlyInAnyOrder(first.assetId(), second.assetId());
        var after = timeline.timeline(principal(owner),
            page2.get(0).takenAt() + "|" + page2.get(0).assetId(), 1, MediaKind.IMAGE);
        assertThat(after).isEmpty();
    }

    @Test
    void bucketsGroupByMonth() throws Exception {
        var owner = newMember();
        uploadPhoto(owner, "2026-05-05T08:00:00");
        uploadPhoto(owner, "2026-05-25T08:00:00");
        // 本地时间月初 00:30(UTC 仍是上个月末):桶必须按本地时区归到 6 月(R16/R13)
        var boundary = uploadPhoto(owner, "2026-06-01T00:30:00");
        uploadPhoto(owner, "2026-07-01T08:00:00");

        // 先钉死入库瞬间:00:30 +08:00 = 前一日 16:30Z。若代码用固定 UTC 解释,
        // 这里会得到 2026-06-01T00:30Z,断言立即失败(不依赖 SQL 会话时区)。
        var boundaryItem = timeline.timeline(principal(owner), null, 50, MediaKind.IMAGE).stream()
            .filter(i -> i.assetId().equals(boundary.assetId()))
            .findFirst().orElseThrow();
        assertThat(boundaryItem.takenAt()).isEqualTo(Instant.parse("2026-05-31T16:30:00Z"));

        var buckets = timeline.buckets(principal(owner), 2026, MediaKind.IMAGE);

        assertThat(buckets).containsExactly(
            new PeriodCount("2026-07", 1),
            new PeriodCount("2026-06", 1),
            new PeriodCount("2026-05", 2));
        assertThat(timeline.buckets(principal(owner), 2026, MediaKind.VIDEO)).isEmpty();

        var albums = timeline.albumsDates(principal(owner));
        assertThat(albums).containsExactly(new YearMonths(2026, buckets));
    }

    @Test
    void userAndGroupGrantsExposeSharedMediaAndDenyWinsOverRead() throws Exception {
        var owner = newMember();
        var photo = uploadPhoto(owner, "2026-06-06T08:00:00");
        var home = files.ensureUserHome(owner);

        var direct = newMember();
        var grouped = newMember();
        var denied = newMember();
        var group = groupService.create("tl-grp-" + UUID.randomUUID().toString().substring(0, 8));
        groupService.addMember(group.id(), grouped.getId());

        assertThat(timeline.timeline(principal(direct), null, 50, null)).isEmpty();

        acls.setAcl(principal(owner), home.getId(), List.of(
            new AclService.EntryDto("USER", direct.getId(), "r", true),
            new AclService.EntryDto("GROUP", group.id(), "r", true),
            // 同一个条目含 r 和 - 时，拒绝优先。
            new AclService.EntryDto("USER", denied.getId(), "r-", true)));

        assertThat(timeline.timeline(principal(direct), null, 50, null))
            .extracting(TimelineItem::assetId).containsExactly(photo.assetId());
        assertThat(timeline.timeline(principal(grouped), null, 50, null))
            .extracting(TimelineItem::assetId).containsExactly(photo.assetId());
        assertThat(timeline.timeline(principal(denied), null, 50, null)).isEmpty();

        assertThat(timeline.requireReadable(principal(direct), photo.assetId()).getId())
            .isEqualTo(photo.assetId());
        assertThat(timeline.requireReadable(principal(grouped), photo.assetId()).getId())
            .isEqualTo(photo.assetId());
    }

    @Test
    void inheritedDenyOverridesBothAncestorAndDeeperReadGrants() throws Exception {
        var owner = newMember();
        var actor = principal(owner);
        var reader = principal(newMember());
        var shared = files.createDir(actor, null, "shared");
        var blocked = files.createDir(actor, shared.id(), "blocked");
        var deeper = files.createDir(actor, blocked.id(), "deeper");
        var hidden = uploadPhoto(owner, deeper.id(), "2026-04-01T08:00:00");

        setUserAcl(actor, shared.id(), reader, "r", true);
        setUserAcl(actor, blocked.id(), reader, "-", true);
        setUserAcl(actor, deeper.id(), reader, "r", true);

        assertHidden(reader, hidden);
        assertThat(timeline.timeline(actor, null, 1, null)).extracting(TimelineItem::assetId)
            .containsExactly(hidden.assetId());
    }

    @Test
    void nonInheritedReadGrantAppliesOnlyToTheTargetNode() throws Exception {
        var owner = newMember();
        var reader = principal(newMember());
        var folder = files.createDir(principal(owner), null, "shared");
        var hidden = uploadPhoto(owner, folder.id(), "2026-05-01T08:00:00");
        var visible = uploadPhoto(owner, "2026-06-01T08:00:00");

        setUserAcl(principal(owner), folder.id(), reader, "r", false);
        assertThat(acls.hasPermission(reader, folder.id(), 'r')).isTrue();
        assertHidden(reader, hidden);

        setUserAcl(principal(owner), visible.nodeId(), reader, "r", false);
        assertOnlyVisible(reader, visible, "2026-06");
    }

    @Test
    void nearestInheritedWriteOnlyGrantReplacesAncestorRead() throws Exception {
        var owner = newMember();
        var reader = principal(newMember());
        var shared = files.createDir(principal(owner), null, "shared");
        var writeOnly = files.createDir(principal(owner), shared.id(), "write-only");
        var hidden = uploadPhoto(owner, writeOnly.id(), "2026-07-01T08:00:00");

        setUserAcl(principal(owner), shared.id(), reader, "rw", true);
        setUserAcl(principal(owner), writeOnly.id(), reader, "w", true);
        assertThat(acls.hasPermission(reader, writeOnly.id(), 'r')).isFalse();
        assertHidden(reader, hidden);
    }

    @Test
    void nonInheritedDenyRejectsTheTargetButKeepsReadInheritanceForChildren() throws Exception {
        var owner = newMember();
        var reader = principal(newMember());
        var shared = files.createDir(principal(owner), null, "shared");
        var denied = files.createDir(principal(owner), shared.id(), "denied-self");
        var visible = uploadPhoto(owner, denied.id(), "2026-08-01T08:00:00");
        var hidden = uploadPhoto(owner, denied.id(), "2026-08-02T08:00:00");

        setUserAcl(principal(owner), shared.id(), reader, "r", true);
        setUserAcl(principal(owner), denied.id(), reader, "-", false);
        setUserAcl(principal(owner), hidden.nodeId(), reader, "-", false);

        assertThat(acls.hasPermission(reader, denied.id(), 'r')).isFalse();
        assertOnlyVisible(reader, visible, "2026-08");
        assertUnreadable(reader, hidden);
    }

    @Test
    void userDenyOverridesGroupReadAtTheSameLevel() throws Exception {
        var owner = newMember();
        var reader = principal(newMember());
        var shared = files.createDir(principal(owner), null, "shared");
        var hidden = uploadPhoto(owner, shared.id(), "2026-09-01T08:00:00");
        var group = groupService.create("tl-grp-" + UUID.randomUUID().toString().substring(0, 8));
        groupService.addMember(group.id(), reader.userId());

        acls.setAcl(principal(owner), shared.id(), List.of(
            new AclService.EntryDto("GROUP", group.id(), "r", true),
            new AclService.EntryDto("USER", reader.userId(), "-", true)));

        assertHidden(reader, hidden);
    }

    @Test
    void ownershipAppliesToOwnMediaEvenUnderAnotherUsersDeniedFolder() throws Exception {
        var owner = newMember();
        var contributor = newMember();
        var reader = principal(contributor);
        var shared = files.createDir(principal(owner), null, "shared");
        setUserAcl(principal(owner), shared.id(), reader, "w", true);
        var visible = uploadPhoto(contributor, shared.id(), "2026-10-01T08:00:00");
        // 显式模拟升级前共享上传归创建者的异属主节点。
        jdbc.update("update nodes set owner_id = ? where id = ?", contributor.getId(), visible.nodeId());
        setUserAcl(principal(owner), files.ensureUserHome(owner).getId(), reader, "-", true);

        assertOnlyVisible(reader, visible, "2026-10");
    }

    private void setUserAcl(SessionPrincipal owner, UUID nodeId, SessionPrincipal reader,
                            String perms, boolean inherit) {
        acls.setAcl(owner, nodeId, List.of(new AclService.EntryDto("USER", reader.userId(), perms, inherit)));
    }

    private void assertOnlyVisible(SessionPrincipal reader, Photo photo, String period) {
        var counts = List.of(new PeriodCount(period, 1));
        assertThat(timeline.timeline(reader, null, 50, null)).extracting(TimelineItem::assetId)
            .containsExactly(photo.assetId());
        assertThat(timeline.buckets(reader, 2026, MediaKind.IMAGE)).isEqualTo(counts);
        assertThat(timeline.albumsDates(reader)).containsExactly(new YearMonths(2026, counts));
        assertThat(timeline.requireReadable(reader, photo.assetId()).getId()).isEqualTo(photo.assetId());
    }

    private void assertHidden(SessionPrincipal reader, Photo photo) {
        assertThat(timeline.timeline(reader, null, 50, null)).isEmpty();
        assertThat(timeline.buckets(reader, 2026, MediaKind.IMAGE)).isEmpty();
        assertThat(timeline.albumsDates(reader)).isEmpty();
        assertUnreadable(reader, photo);
    }

    private void assertUnreadable(SessionPrincipal reader, Photo photo) {
        assertThatThrownBy(() -> timeline.requireReadable(reader, photo.assetId()))
            .isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void trashedAncestorHidesAclGrantedSubtreeForGranteeAndOwner() throws Exception {
        var owner = newMember();
        var home = files.ensureUserHome(owner);
        var parent = files.createDir(principal(owner), home.getId(),
            "album-parent-" + UUID.randomUUID());
        var shared = files.createDir(principal(owner), parent.id(),
            "album-shared-" + UUID.randomUUID());
        var photo = uploadPhoto(owner, shared.id(), "2026-11-11T08:00:00");

        var grantee = newMember();
        acls.setAcl(principal(owner), shared.id(),
            List.of(new AclService.EntryDto("USER", grantee.getId(), "r", true)));

        assertThat(timeline.timeline(principal(grantee), null, 50, null))
            .extracting(TimelineItem::assetId).containsExactly(photo.assetId());
        assertThat(timeline.buckets(principal(grantee), 2026, MediaKind.IMAGE))
            .containsExactly(new PeriodCount("2026-11", 1));

        // 只回收父目录，独立授权的 shared 子树也必须从读取范围剪掉。
        files.trash(principal(owner), parent.id());

        assertHidden(principal(grantee), photo);
        var admin = principal(users.findByUsername("admin").orElseThrow());
        assertThat(timeline.timeline(admin, null, 200, null)).extracting(TimelineItem::assetId)
            .doesNotContain(photo.assetId());
        assertUnreadable(admin, photo);

        files.restore(principal(owner), parent.id());
        assertThat(timeline.timeline(principal(grantee), null, 50, null))
            .extracting(TimelineItem::assetId).containsExactly(photo.assetId());
        assertThat(timeline.requireReadable(principal(grantee), photo.assetId()).getId())
            .isEqualTo(photo.assetId());
    }

    @Test
    void trashingDirectoryPrunesItsSubtreeAndRestoreBringsItBack() throws Exception {
        var owner = newMember();
        var home = files.ensureUserHome(owner);
        var dir = files.createDir(principal(owner), home.getId(), "trip-" + UUID.randomUUID());
        var photo = uploadPhoto(owner, dir.id(), "2026-09-09T08:00:00");

        assertThat(timeline.timeline(principal(owner), null, 200, null))
            .extracting(TimelineItem::assetId).contains(photo.assetId());

        // M2 回收站是逐节点的:删目录不会级联标记子节点,时间线必须自行剪掉整棵子树
        files.trash(principal(owner), dir.id());
        assertThat(timeline.timeline(principal(owner), null, 200, null))
            .extracting(TimelineItem::assetId).doesNotContain(photo.assetId());
        assertThat(timeline.buckets(principal(owner), 2026, MediaKind.IMAGE)).isEmpty();

        files.restore(principal(owner), dir.id());
        assertThat(timeline.timeline(principal(owner), null, 200, null))
            .extracting(TimelineItem::assetId).contains(photo.assetId());
    }

    @Test
    void adminTimelineSeesAllTopLevelMediaWhileMembersSeeOnlyTheirOwn() throws Exception {
        var admin = users.findByUsername("admin").orElseThrow();
        var member = newMember();
        var memberPhoto = uploadPhoto(member, "2037-10-01T08:00:00");
        var adminPhoto = uploadPhoto(admin, "2037-10-02T08:00:00");

        assertThat(timeline.timeline(principal(admin), null, 200, null))
            .extracting(TimelineItem::assetId)
            .contains(memberPhoto.assetId(), adminPhoto.assetId());
        // ADMIN 的列表可见性与单条读取(AclService 短路)保持一致
        assertThat(timeline.requireReadable(principal(admin), memberPhoto.assetId()).getId())
            .isEqualTo(memberPhoto.assetId());

        assertThat(timeline.timeline(principal(member), null, 200, null))
            .extracting(TimelineItem::assetId)
            .contains(memberPhoto.assetId())
            .doesNotContain(adminPhoto.assetId());
        assertThat(timeline.buckets(principal(member), 2037, MediaKind.IMAGE))
            .containsExactly(new PeriodCount("2037-10", 1));
    }

    @Test
    void requireReadableReturnsAssetForOwner() throws Exception {
        var owner = newMember();
        var photo = uploadPhoto(owner, "2026-08-08T08:00:00");

        var asset = timeline.requireReadable(principal(owner), photo.assetId());

        assertThat(asset.getId()).isEqualTo(photo.assetId());
        assertThat(asset.getNodeId()).isEqualTo(photo.nodeId());
        assertThat(asset.getKind()).isEqualTo(MediaKind.IMAGE);
    }
}
