package com.pnas.server.blobstore;

import com.pnas.server.GcTestSupport;
import com.pnas.server.common.PnasProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GcInventoryTest {
    @TempDir Path temp;
    Path root;
    DerivedStore derived;
    BlobStore blobs;
    GcInventory inventory;
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    String sha = "a".repeat(64);

    @BeforeEach
    void prepare() throws IOException {
        root = temp.toRealPath().resolve("source");
        var props = new PnasProperties(root, null, null, null, null);
        blobs = new FileBlobStore(root);
        derived = new DerivedStore(props);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(GcTestSupport.marker(root)));
        inventory = new GcInventory(props, blobs, derived, jdbc);
    }

    private void write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    static Path hls(DerivedStore derived, String hash) throws IOException {
        Path bundle = derived.transcodeDir(hash);
        Files.createDirectories(bundle.resolve("source"));
        Files.writeString(bundle.resolve("master.m3u8"), "#EXTM3U\nsource/index.m3u8\n");
        Files.writeString(bundle.resolve("source/index.m3u8"), "#EXTM3U\nseg_00000.ts\n#EXT-X-ENDLIST\n");
        Files.writeString(bundle.resolve("source/seg_00000.ts"), "片段");
        return bundle;
    }

    @Test
    void acceptsOnlyExactSourcePathsAndClosedPublications() throws Exception {
        for (String other : List.of("tmp", "snapshots", "pool", "export", "derived/transcode/aa/.hls-tmp")) {
            write(root.resolve(other + "/blobs/aa/" + sha), "不能动");
        }
        write(root.resolve("blobs/bb/" + sha), "错分片");
        Path blob = blobs.blobPath(sha);
        write(blob, "块");
        Files.createSymbolicLink(blob.resolveSibling("aa" + "b".repeat(62)), blob);
        Path pool = root.resolve("pool/blobs");
        write(pool.resolve("cc/" + "c".repeat(64)), "快照");
        Files.createSymbolicLink(root.resolve("blobs/cc"), pool.resolve("cc"));
        Files.createLink(root.resolve("blobs/aa/aa" + "d".repeat(62)), pool.resolve("aa/" + sha));
        for (int size : List.of(256, 512, 1024)) write(derived.thumbPath(sha, size), "图");
        write(derived.posterPath(sha), "海报");
        var valid = hls(derived, sha);
        var unknown = hls(derived, "b".repeat(64));
        write(unknown.resolve("source/seg_00001.ts"), "未列出");
        var linked = hls(derived, "d".repeat(64));
        Files.createSymbolicLink(linked.resolve("480p"), valid.resolve("source"));
        try (var scan = inventory.scan()) {
            assertThat(scan.map(GcInventory.PhysicalObject::path)).containsExactlyInAnyOrder(blob,
                derived.thumbPath(sha, 256), derived.thumbPath(sha, 512), derived.posterPath(sha), valid);
        }
    }

    @Test
    void detachedBlobStoreAndSymlinkedRootAreNotScanned() throws Exception {
        Path original = Files.move(root.resolve("blobs"), temp.resolve("volume"));
        Files.createDirectories(root.resolve("blobs"));
        assertThatThrownBy(() -> inventory.scan().toList()).isInstanceOf(IOException.class);
        Files.delete(root.resolve("blobs"));
        Files.createSymbolicLink(root.resolve("blobs"), original);
        assertThatThrownBy(() -> inventory.scan().toList()).isInstanceOf(IOException.class);
    }

    @Test
    void replacementOfAncestorsAfterReviewCannotReachSnapshotFiles() throws Exception {
        Path path = blobs.blobPath(sha);
        write(path, "快照");
        GcInventory.PhysicalObject observed;
        try (var scan = inventory.scan()) { observed = scan.findFirst().orElseThrow(); }
        Path pool = Files.move(path.getParent(), temp.resolve("snapshot"));
        Files.createSymbolicLink(path.getParent(), pool);
        assertThat(inventory.delete(observed, () -> {})).isFalse();
        assertThat(pool.resolve(sha)).hasContent("快照");
    }

    @Test
    void replacingSourceRootWithLinkAtUnlinkCannotDeleteMovedVolume() throws Exception {
        write(blobs.blobPath(sha), "原卷");
        GcInventory.PhysicalObject observed;
        try (var scan = inventory.scan()) { observed = scan.findFirst().orElseThrow(); }
        Path pool = Files.move(root, temp.resolve("unmounted"));
        Files.createSymbolicLink(root, pool);
        assertThatThrownBy(() -> inventory.delete(observed, () -> {})).isInstanceOf(IOException.class);
        assertThat(pool.resolve("blobs/aa/" + sha)).hasContent("原卷");
    }

    @Test
    void switchingShardAtFinalLeaseCheckCannotRedirectUnlink() throws Exception {
        Path blob = blobs.blobPath(sha);
        write(blob, "原卷");
        Path pool = temp.resolve("pool");
        write(pool.resolve(sha), "独立快照");
        var observed = inventory.current(new GcInventory.ObjectKey("BLOB", sha, ""));
        Path detached = temp.resolve("detached");
        assertThatThrownBy(() -> inventory.delete(observed, () -> {
            try {
                Files.move(blob.getParent(), detached);
                Files.createSymbolicLink(blob.getParent(), pool);
            } catch (IOException e) { throw new AssertionError(e); }
        })).isInstanceOf(IOException.class);
        assertThat(pool.resolve(sha)).hasContent("独立快照");
        assertThat(detached.resolve(sha)).hasContent("原卷");
    }

    @Test
    void movingShardDuringSecondLeaseCheckPreservesBothDirectories() throws Exception {
        Path blob = blobs.blobPath(sha);
        write(blob, "原分片");
        var observed = inventory.current(new GcInventory.ObjectKey("BLOB", sha, ""));
        Path detached = temp.resolve("detached");
        var checks = new AtomicInteger();
        var failure = catchThrowable(() -> inventory.delete(observed, () -> {
            if (checks.incrementAndGet() != 2) return;
            try {
                Files.move(blob.getParent(), detached);
                write(blob, "新分片");
            } catch (IOException e) { throw new AssertionError(e); }
        }));
        assertThat(checks).hasValue(2);
        assertThat(detached.resolve(sha)).hasContent("原分片");
        assertThat(blob).hasContent("新分片");
        // 必须由两个平台共用的末次复核拒绝，不能靠 Darwin 后续的 fstatat 兜底。
        assertThat(failure).isInstanceOf(IOException.class).hasMessage("源目录链已变化");
    }

    @Test
    void relinkingHigherAncestorToSameDirectoryAtLeaseCheckMustNotDeleteThroughAlias() throws Exception {
        Path blob = blobs.blobPath(sha);
        write(blob, "已移走");
        var observed = inventory.current(new GcInventory.ObjectKey("BLOB", sha, ""));
        Path detached = temp.resolve("detached");
        assertThatThrownBy(() -> inventory.delete(observed, () -> {
            try {
                Files.move(root, detached);
                Files.createSymbolicLink(root, detached);
            } catch (IOException e) { throw new AssertionError(e); }
        })).isInstanceOf(IOException.class);
        assertThat(detached.resolve(root.relativize(blob))).hasContent("已移走");
    }

    @Test
    void sameSizeWriteDuringFinalLeaseCheckCannotUseOldIdentity() throws Exception {
        Path blob = blobs.blobPath(sha);
        write(blob, "原卷");
        var observed = inventory.current(new GcInventory.ObjectKey("BLOB", sha, ""));
        assertThatThrownBy(() -> inventory.delete(observed, () -> {
            try {
                Files.writeString(blob, "替换");
                Files.setLastModifiedTime(blob, java.nio.file.attribute.FileTime.fromMillis(123456789));
            } catch (IOException e) { throw new AssertionError(e); }
        })).isInstanceOf(IOException.class);
        assertThat(blob).hasContent("替换");
    }

    @Test
    void linkBeforeParentCannotRedirectInventoryToLexicallyNormalizedTree() throws Exception {
        Path target = Files.createDirectories(temp.resolve("other/subdir"));
        Path ambiguous = Files.createSymbolicLink(root.resolve("link"), target).resolve("..");
        var props = new PnasProperties(ambiguous, null, null, null, null);
        var store = new FileBlobStore(ambiguous);
        var previews = new DerivedStore(props);
        write(blobs.blobPath(sha), "不是写入根");
        assertThat(store.blobPath(sha).getParent().getParent().toRealPath()).isNotEqualTo(root.resolve("blobs"));
        assertThatThrownBy(() -> {
            try (var scan = new GcInventory(props, store, previews, jdbc).scan()) { scan.toList(); }
        }).isInstanceOf(IOException.class);
    }

    @Test
    void changedSourceMountStopsScan() throws Exception {
        Files.move(root, temp.resolve("detached"));
        Files.createDirectories(root.resolve("blobs"));
        Files.createDirectories(root.resolve("derived/thumbs"));
        assertThatThrownBy(() -> inventory.scan().toList()).isInstanceOf(IOException.class);
    }
}
