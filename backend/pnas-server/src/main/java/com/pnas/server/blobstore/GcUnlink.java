package com.pnas.server.blobstore;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 每次只接收一个已核对的条目。固定父目录后，删除只使用单个相对名称，绝不回退到路径删除。 */
final class GcUnlink {
    private GcUnlink() {}

    static void remove(Path path, Map<String, Object> entry, Map<String, Object> parent,
                       Runnable verifyLeases) throws IOException {
        try {
            if (Platform.isMac() && Platform.ARCH.equals("aarch64")) {
                Darwin.remove(path, entry, parent, verifyLeases);
                return;
            }
            try (var root = Files.newDirectoryStream(path.getRoot())) {
                if (!(root instanceof SecureDirectoryStream<Path> secure)) throw new IOException("不支持安全目录句柄");
                descend(secure, path, 0, entry, parent, verifyLeases);
            }
        } catch (LinkageError unavailable) {
            throw new IOException("无法使用安全目录句柄", unavailable);
        }
    }

    private static void descend(SecureDirectoryStream<Path> directory, Path path, int depth,
                                Map<String, Object> entry, Map<String, Object> parent,
                                Runnable verifyLeases) throws IOException {
        if (depth < path.getNameCount() - 1) {
            try (var next = directory.newDirectoryStream(path.getName(depth), NOFOLLOW_LINKS)) {
                descend(next, path, depth + 1, entry, parent, verifyLeases);
            }
            return;
        }
        var pinned = directory.getFileAttributeView(BasicFileAttributeView.class).readAttributes();
        require(parent.get("fileKey").equals(pinned.fileKey()));
        Path name = path.getFileName();
        var target = directory.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS);
        verifyForUnlink(path, entry, parent, verifyLeases);
        var current = target.readAttributes();
        require(entry.get("fileKey").equals(current.fileKey()));
        if (current.isDirectory()) directory.deleteDirectory(name);
        else {
            require(current.isRegularFile() && entry.get("size").equals(current.size())
                && entry.get("lastModifiedTime").equals(current.lastModifiedTime()));
            directory.deleteFile(name);
        }
    }

    private static void verifyForUnlink(Path path, Map<String, Object> entry, Map<String, Object> parent,
                                        Runnable verifyLeases) throws IOException {
        verifyLeases.run();
        checkPath(path, entry, parent);
        // 逐层检查可能耗时；再次验锁也可能阻塞，期间已固定的目录可能被移出源树。
        verifyLeases.run();
        checkPath(path, entry, parent);
    }

    private static void checkPath(Path path, Map<String, Object> entry, Map<String, Object> parent) throws IOException {
        // 不能仅核对末级父目录的 inode：更高一级可能已经移走，再被软链接指回。
        Path cursor = path.getRoot();
        for (Path part : path.getParent()) {
            cursor = cursor.resolve(part);
            var live = Files.readAttributes(cursor, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!live.isDirectory() || (cursor.equals(path.getParent()) && !parent.get("fileKey").equals(live.fileKey()))) {
                throw new IOException("源目录链已变化");
            }
        }
        if (Boolean.TRUE.equals(entry.get("isRegularFile"))) {
            var live = Files.readAttributes(path, "unix:ino,dev,nlink,ctime", NOFOLLOW_LINKS);
            for (var attr : live.entrySet()) require(attr.getValue().equals(entry.get(attr.getKey())));
        }
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("删除条目或目录句柄已变化");
    }

    // Darwin arm64 的 sys/fcntl.h、sys/stat.h；其它 ABI 不套用此布局或标志。
    private interface Darwin extends Library {
        Darwin LIB = Native.load(Platform.C_LIBRARY_NAME, Darwin.class);
        int AT_FDCWD = -2, AT_SYMLINK_NOFOLLOW_ANY = 0x800, AT_REMOVEDIR = 0x80;
        int O_DIRECTORY = 0x100000, O_CLOEXEC = 0x1000000, O_NOFOLLOW_ANY = 0x20000000;

        int openat(int dir, String path, int flags);
        int fstatat(int dir, String name, Memory stat, int flags);
        int unlinkat(int dir, String name, int flags);
        int close(int fd);

        static void remove(Path path, Map<String, Object> entry, Map<String, Object> parent,
                           Runnable verifyLeases) throws IOException {
            String name = path.getFileName().toString();
            boolean directory = Boolean.TRUE.equals(entry.get("isDirectory"));
            int fd = LIB.openat(AT_FDCWD, path.getParent().toString(), O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW_ANY);
            require(fd >= 0);
            try (var stat = new Memory(144)) {
                check(fd, ".", stat, parent, true);
                verifyForUnlink(path, entry, parent, verifyLeases);
                check(AT_FDCWD, path.getParent().toString(), stat, parent, true);
                check(fd, name, stat, entry, directory);
                require(LIB.unlinkat(fd, name, directory ? AT_REMOVEDIR : 0) == 0);
            } finally {
                LIB.close(fd);
            }
        }

        private static void check(int fd, String name, Memory stat, Map<String, Object> expected,
                                  boolean directory) throws IOException {
            require(LIB.fstatat(fd, name, stat, AT_SYMLINK_NOFOLLOW_ANY) == 0);
            // st_dev、st_mode、st_nlink、st_ino；目录中每次移除成员都会改变目录时间。
            require((int) (long) expected.get("dev") == stat.getInt(0) && expected.get("ino").equals(stat.getLong(8)));
            int type = stat.getShort(4) & 0170000;
            require(directory ? type == 0040000 : type == 0100000 && stat.getShort(6) == 1
                && expected.get("size").equals(stat.getLong(96))
                && expected.get("lastModifiedTime").equals(time(stat, 48))
                && expected.get("ctime").equals(time(stat, 64)));
        }

        private static FileTime time(Memory stat, int offset) {
            return FileTime.from(Instant.ofEpochSecond(stat.getLong(offset), stat.getLong(offset + 8)));
        }
    }
}
