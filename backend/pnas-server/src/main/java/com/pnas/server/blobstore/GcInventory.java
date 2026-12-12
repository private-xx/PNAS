package com.pnas.server.blobstore;

import com.pnas.server.common.PnasProperties;
import com.pnas.server.stream.HlsFiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 从白名单入口向下逐层验证。绝不从数据根递归搜索，也不接受数据库提供的路径。 */
@Component
public class GcInventory {
    public record ObjectKey(String kind, String sha, String variant) {}
    public record PhysicalObject(ObjectKey key, Path path, String identity, long bytes) {}
    private record Area(String kind, Path base, Pattern file, boolean required) {}
    private record Snapshot(PhysicalObject object, NavigableMap<Path, Map<String, Object>> entries,
                            Map<String, Object> parent) {}
    private static final Pattern SHARD = Pattern.compile("[0-9a-f]{2}");
    private static final String SHA = "([0-9a-f]{64})";
    private final Path root;
    private final BlobStore blobs;
    private final DerivedStore derived;
    private final List<Area> areas;
    private final Object device;
    private final JdbcTemplate jdbc;

    public GcInventory(PnasProperties props, BlobStore blobs, DerivedStore derived, JdbcTemplate jdbc) throws IOException {
        root = absolute(props.dataDir());
        this.blobs = blobs;
        this.derived = derived;
        this.jdbc = jdbc;
        verifyRoot();
        device = attributes(root).get("dev");
        areas = List.of(new Area("BLOB", root.resolve("blobs"), Pattern.compile(SHA), true),
            new Area("THUMB", root.resolve("derived/thumbs"), Pattern.compile(SHA + "-(256|512)\\.jpg"), true),
            new Area("POSTER", root.resolve("derived/posters"), Pattern.compile(SHA + "\\.jpg"), false),
            new Area("HLS", root.resolve("derived/transcode"), Pattern.compile(SHA), false));
    }

    private static Path absolute(Path p) throws IOException {
        // 不能先折叠 link/..：写入端保留原始路径，内核会先解析 link。
        Path raw = p.toAbsolutePath();
        for (Path part : raw) {
            if (part.toString().equals("..")) throw new IOException("源路径含上级目录");
        }
        return raw.normalize(); // 只余无歧义的 .（含默认配置 ./data）
    }

    private void verifyRoot() throws IOException {
        if (root.getParent() == null) throw new IOException("源数据根无效");
        Path path = root.getRoot();
        for (Path part : root) {
            path = path.resolve(part);
            if (!Boolean.TRUE.equals(attributes(path).get("isDirectory"))) throw new IOException("源路径不是独立目录");
        }
        if (!root.equals(root.toRealPath())) throw new IOException("源路径不规范");
    }

    private static Map<String, Object> attributes(Path p) throws IOException {
        return Files.readAttributes(p, "unix:*", NOFOLLOW_LINKS);
    }

    private Map<String, Object> checked(Path p) throws IOException {
        var attr = attributes(p);
        if (device == null || !device.equals(attr.get("dev")) || attr.get("fileKey") == null) {
            throw new IOException("源数据卷或文件身份异常");
        }
        return attr;
    }

    Path sourceRoot() { return root; }

    void verifySource() throws IOException {
        verifyRoot();
        var rows = jdbc.queryForList("""
            select source_id,device,root_inode,marker_inode,blobs_inode,derived_inode,thumbs_inode
            from gc_source where singleton
            """);
        if (rows.size() != 1) throw new IOException("源卷未绑定");
        var binding = rows.getFirst();
        if (device == null || !device.equals(binding.get("device"))) throw new IOException("源设备已变化");
        requireDirectory(root, binding.get("root_inode"));
        Path marker = root.resolve(".pnas-source-" + (UUID) binding.get("source_id"));
        var attr = checked(marker);
        if (!regular(attr) || !attr.get("size").equals(0L) || !attr.get("ino").equals(binding.get("marker_inode"))) {
            throw new IOException("源卷标识异常");
        }
        // Linux 同一设备上的绑定挂载不改变 dev；源根下面不允许再挂载其它树。
        if (System.getProperty("os.name").equals("Linux")) {
            try (var mounts = Files.lines(Path.of("/proc/self/mountinfo"))) {
                String prefix = root.toString().replace("\\", "\\134").replace(" ", "\\040")
                    .replace("\t", "\\011").replace("\n", "\\012") + "/";
                if (mounts.anyMatch(line -> line.split(" ", 6)[4].startsWith(prefix))) {
                    throw new IOException("源数据下存在其它挂载");
                }
            }
        }
        requireDirectory(root.resolve("blobs"), binding.get("blobs_inode"));
        requireDirectory(root.resolve("derived"), binding.get("derived_inode"));
        requireDirectory(root.resolve("derived/thumbs"), binding.get("thumbs_inode"));
        for (Area area : areas) {
            if (area.required()) continue;
            try {
                requireDirectory(area.base(), null);
            } catch (NoSuchFileException missing) {
                // 海报、转码目录按需创建。
            }
        }
    }

    private void requireDirectory(Path path, Object inode) throws IOException {
        var attr = checked(path);
        if (!Boolean.TRUE.equals(attr.get("isDirectory")) || (inode != null && !inode.equals(attr.get("ino")))) {
            throw new IOException("存储目录异常");
        }
    }

    public Stream<PhysicalObject> scan() throws IOException {
        verifySource();
        return areas.stream().flatMap(area -> list(area.base(), area.required())
            .filter(shard -> SHARD.matcher(shard.getFileName().toString()).matches())
            .flatMap(shard -> list(shard, false)).map(file -> identify(area, file))).filter(Objects::nonNull);
    }

    private Stream<Path> list(Path directory, boolean required) {
        try {
            if (!Boolean.TRUE.equals(checked(directory).get("isDirectory"))) {
                if (!required) return Stream.empty();
                throw new IOException("存储目录异常");
            }
            return Files.list(directory);
        } catch (NoSuchFileException e) {
            if (!required) return Stream.empty();
            throw new UncheckedIOException(e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private PhysicalObject identify(Area area, Path file) {
        var match = area.file().matcher(file.getFileName().toString());
        if (!match.matches()) return null;
        var key = new ObjectKey(area.kind(), match.group(1), match.groupCount() == 2 ? match.group(2) : "");
        try {
            if (!file.equals(path(key))) return null;
            return current(key);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path path(ObjectKey key) throws IOException {
        String sha = key.sha();
        if (!sha.matches(SHA)) throw new IllegalArgumentException("非法对象哈希");
        var file = absolute(switch (key.kind()) {
            case "BLOB" -> blobs.blobPath(sha);
            case "THUMB" -> derived.thumbPath(sha, Integer.parseInt(key.variant()));
            case "POSTER" -> derived.posterPath(sha);
            case "HLS" -> derived.transcodeDir(sha);
            default -> throw new IllegalArgumentException("未知存储类型");
        });
        if (!file.startsWith(root)) throw new IOException("对象不属于源卷");
        return file;
    }

    PhysicalObject current(ObjectKey key) throws IOException {
        Snapshot snapshot = inspect(key);
        return snapshot == null ? null : snapshot.object();
    }

    private Snapshot inspect(ObjectKey key) throws IOException {
        Path file = path(key);
        try {
            Path parent = root;
            var directory = checked(root);
            for (Path part : root.relativize(file.getParent())) {
                parent = parent.resolve(part);
                directory = checked(parent);
                if (!Boolean.TRUE.equals(directory.get("isDirectory"))) return null;
            }
            var entries = new TreeMap<Path, Map<String, Object>>();
            var attr = checked(file);
            if (key.kind().equals("HLS")) {
                if (!Boolean.TRUE.equals(attr.get("isDirectory")) || !bundle(file, entries)) return null;
            } else if (!regular(attr)) return null;
            entries.put(file, attr);
            long bytes = 0;
            var signature = new StringBuilder();
            for (var entry : entries.entrySet()) {
                var a = entry.getValue();
                if (Boolean.TRUE.equals(a.get("isRegularFile"))) bytes = Math.addExact(bytes, (long) a.get("size"));
                signature.append(root.relativize(entry.getKey())).append(':').append(a.get("fileKey"))
                    .append(':').append(a.get("creationTime")).append(':').append(a.get("ctime"))
                    .append(':').append(a.get("lastModifiedTime")).append(':').append(a.get("size")).append('\n');
            }
            String identity = Sha256.hex(signature.toString().getBytes(StandardCharsets.UTF_8));
            return new Snapshot(new PhysicalObject(key, file, identity, bytes),
                entries.descendingMap(), directory);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private static boolean regular(Map<String, Object> attr) {
        return Boolean.TRUE.equals(attr.get("isRegularFile")) && ((Number) attr.get("nlink")).longValue() == 1;
    }

    private boolean bundle(Path root, Map<Path, Map<String, Object>> entries) throws IOException {
        try (var children = Files.newDirectoryStream(root)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                var attr = checked(child);
                entries.put(child, attr);
                if (name.equals("master.m3u8") && regular(attr)) continue;
                if (!HlsFiles.isProfile(name) || !Boolean.TRUE.equals(attr.get("isDirectory"))) return false;
                try (var files = Files.newDirectoryStream(child)) {
                    for (Path part : files) {
                        String partName = part.getFileName().toString();
                        if (!partName.equals("index.m3u8") && !HlsFiles.isSegment(partName)) return false;
                        var partAttr = checked(part);
                        if (!regular(partAttr)) return false;
                        entries.put(part, partAttr);
                    }
                }
            }
        }
        return HlsFiles.closedPublication(root, entries.keySet());
    }

    /** 发布锁和维护排他锁仍在。仅删除刚复验过的确切集合，不能递归清空目录。 */
    boolean delete(PhysicalObject expected, Runnable verifyLeases) throws IOException {
        verifySource();
        Snapshot latest = inspect(expected.key());
        if (latest == null || !expected.equals(latest.object())) return false;
        for (var entry : latest.entries().entrySet()) {
            Path path = entry.getKey();
            var parent = path.equals(expected.path()) ? latest.parent() : latest.entries().get(path.getParent());
            GcUnlink.remove(path, entry.getValue(), parent, verifyLeases);
        }
        return true;
    }
}
