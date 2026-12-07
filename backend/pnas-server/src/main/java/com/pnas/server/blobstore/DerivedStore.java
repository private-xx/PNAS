package com.pnas.server.blobstore;

import com.pnas.server.common.PnasProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** 派生资源存储，目录按 SHA-256 前两位分片。 */
@Component
public class DerivedStore {

    private final Path derivedRoot;
    private final Path thumbsRoot;

    public DerivedStore(PnasProperties props) throws IOException {
        this.derivedRoot = props.dataDir().resolve("derived");
        this.thumbsRoot = derivedRoot.resolve("thumbs");
        Files.createDirectories(thumbsRoot);
    }

    public Path thumbPath(String versionSha, int size) {
        return thumbsRoot.resolve(versionSha.substring(0, 2)).resolve(versionSha + "-" + size + ".jpg");
    }

    public boolean exists(String versionSha, int size) {
        return Files.exists(thumbPath(versionSha, size));
    }

    public InputStream open(String versionSha, int size) throws IOException {
        return Files.newInputStream(thumbPath(versionSha, size));
    }

    public void writeAtomic(String versionSha, int size, byte[] jpeg) throws IOException {
        writeJpegAtomic(thumbPath(versionSha, size), jpeg);
    }

    public Path posterPath(String sha) {
        return derivedRoot.resolve("posters").resolve(sha.substring(0, 2)).resolve(sha + ".jpg");
    }

    public boolean posterExists(String sha) {
        return Files.exists(posterPath(sha));
    }

    public InputStream openPoster(String sha) throws IOException {
        return Files.newInputStream(posterPath(sha));
    }

    public void writePosterAtomic(String sha, byte[] jpeg) throws IOException {
        writeJpegAtomic(posterPath(sha), jpeg);
    }

    public Path transcodeDir(String versionSha) {
        return transcodeRoot().resolve(versionSha.substring(0, 2)).resolve(versionSha);
    }

    public Path transcodeRoot() {
        return derivedRoot.resolve("transcode");
    }

    private static void writeJpegAtomic(Path target, byte[] jpeg) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), ".jpeg-", ".tmp");
        try {
            Files.write(tmp, jpeg);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
