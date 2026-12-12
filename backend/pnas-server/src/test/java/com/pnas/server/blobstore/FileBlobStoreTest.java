package com.pnas.server.blobstore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.assertj.core.api.Assertions.assertThat;

class FileBlobStoreTest {
    @TempDir Path dir;

    @Test
    void storesVerifiesAndDeduplicates() throws Exception {
        byte[] data = "hello-pnas-分块内容".getBytes(StandardCharsets.UTF_8);
        String sha = Sha256.hex(data);
        var store = new FileBlobStore(dir);
        store.store(new ByteArrayInputStream(data), data.length, sha);
        assertThat(store.exists(sha)).isTrue();
        store.store(new ByteArrayInputStream(data), data.length, sha); // 重复写不报错
        byte[] read = store.open(sha).readAllBytes();
        assertThat(read).isEqualTo(data);
    }

    @Test
    void dedupRequiresRealFileWithDeclaredSize() throws Exception {
        byte[] data = {1, 2};
        String sha = Sha256.hex(data);
        var store = new FileBlobStore(dir);
        store.store(new ByteArrayInputStream(data), data.length, sha);
        // 扫描时为 3 字节，实际读取时已缩短为命中去重的 2 字节。
        assertThrows(IOException.class, () -> store.store(new ByteArrayInputStream(data), 3, sha));
        Path other = Files.move(store.blobPath(sha), dir.resolve("other"));
        Files.createSymbolicLink(store.blobPath(sha), other);
        assertThrows(IOException.class, () -> store.store(new ByteArrayInputStream(data), 2, sha));
    }

    @Test
    void wrongDeclaredSizeIsRejected() throws Exception {
        byte[] data = "size-check".getBytes(StandardCharsets.UTF_8);
        String sha = Sha256.hex(data);
        var store = new FileBlobStore(dir);

        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
            () -> store.store(new ByteArrayInputStream(data), data.length + 1, sha));
        assertThat(store.exists(sha)).isFalse(); // 未通过长度校验的块不得入库
    }
}
