package com.pnas.server.blobstore;

import com.pnas.server.common.PnasProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
public class FileBlobStore implements BlobStore {
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private final Path root;

    public FileBlobStore(Path root) throws IOException {
        this.root = root;
        Files.createDirectories(root.resolve("blobs"));
        Files.createDirectories(root.resolve("tmp"));
    }

    @Autowired
    public FileBlobStore(PnasProperties props) throws IOException {
        this(props.dataDir());
    }

    @Override public Path blobPath(String sha) {
        return root.resolve("blobs").resolve(sha.substring(0, 2)).resolve(sha);
    }

    @Override public boolean exists(String sha) { return Files.exists(blobPath(sha)); }

    private Path checkedPath(String sha) throws IOException {
        if (sha == null || !SHA.matcher(sha).matches()) throw new IOException("invalid chunk hash");
        Path path = blobPath(sha);
        if (Files.isSymbolicLink(root.resolve("blobs")) || Files.isSymbolicLink(path.getParent())) {
            throw new IOException("invalid chunk directory");
        }
        return path;
    }

    @Override public void verifySize(String sha, long size) throws IOException {
        var attrs = Files.readAttributes(checkedPath(sha), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.size() != size) throw new IOException("invalid stored chunk");
    }

    @Override public void store(InputStream in, long size, String sha) throws IOException {
        Path target = checkedPath(sha);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            verifySize(sha, size);
            return;
        }
        Path tmp = root.resolve("tmp").resolve(UUID.randomUUID() + ".tmp");
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) { throw new IllegalStateException(e); }
        long total = 0;
        try (in; var out = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) { out.write(buf, 0, n); md.update(buf, 0, n); total += n; }
            }
        }
        String actual = HexFormat.of().formatHex(md.digest());
        if (!actual.equals(sha)) {
            Files.deleteIfExists(tmp);
            throw new IOException("chunk sha256 mismatch: expected " + sha + " got " + actual);
        }
        if (total != size) {
            // 长度必须与声明一致,否则重组出的文件会错位(FR-FS-02 校验)
            Files.deleteIfExists(tmp);
            throw new IOException("chunk size mismatch: expected " + size + " got " + total);
        }
        Files.createDirectories(target.getParent());
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (FileAlreadyExistsException e) {
            // 并发写入相同哈希:目标已由另一次上传落盘,丢弃本次临时文件即为成功(去重语义)
            Files.deleteIfExists(tmp);
            verifySize(sha, size);
        }
    }

    @Override public InputStream open(String sha) throws IOException {
        return Files.newInputStream(blobPath(sha));
    }
}
