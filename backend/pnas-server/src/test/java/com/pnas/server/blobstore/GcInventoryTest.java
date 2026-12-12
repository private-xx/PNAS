package com.pnas.server.blobstore;

import com.pnas.server.common.PnasProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class GcInventoryTest {
    @TempDir Path temp;
    Path root;
    DerivedStore derived;
    BlobStore blobs;
    GcInventory inventory;
    String sha = "a".repeat(64);

    @BeforeEach
    void prepare() throws IOException {
        root = temp.toRealPath().resolve("source");
        var props = new PnasProperties(root, null, null, null, null);
        blobs = new FileBlobStore(root);
        derived = new DerivedStore(props);
        inventory = new GcInventory(props, blobs, derived);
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
        assertThat(inventory.delete(observed)).isFalse();
        assertThat(pool.resolve(sha)).hasContent("快照");
    }

    @Test
    void replacingSourceRootWithLinkAtUnlinkCannotDeleteMovedVolume() throws Exception {
        write(blobs.blobPath(sha), "原卷");
        GcInventory.PhysicalObject observed;
        try (var scan = inventory.scan()) { observed = scan.findFirst().orElseThrow(); }
        Path pool = Files.move(root, temp.resolve("unmounted"));
        Files.createSymbolicLink(root, pool);
        assertThatThrownBy(() -> inventory.delete(observed)).isInstanceOf(IOException.class);
        assertThat(pool.resolve("blobs/aa/" + sha)).hasContent("原卷");
    }

    @Test
    void changedSourceMountStopsScan() throws Exception {
        Files.move(root, temp.resolve("detached"));
        Files.createDirectories(root.resolve("blobs"));
        Files.createDirectories(root.resolve("derived/thumbs"));
        assertThatThrownBy(() -> inventory.scan().toList()).isInstanceOf(IOException.class);
    }
}
