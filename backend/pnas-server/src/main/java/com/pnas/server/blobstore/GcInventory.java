package com.pnas.server.blobstore;

import com.pnas.server.common.PnasProperties;
import com.pnas.server.stream.HlsFiles;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 从白名单入口向下逐层验证。绝不从数据根递归搜索，也不接受数据库提供的路径。 */
@Component
public class GcInventory {
    public record ObjectKey(String kind, String sha, String variant) {}
    public record PhysicalObject(ObjectKey key, Path path, String identity, long bytes) {}
    private record Area(String kind, Path base, Pattern file, boolean required) {}
    private record Snapshot(PhysicalObject object, List<Path> children) {}
    private static final Pattern SHARD = Pattern.compile("[0-9a-f]{2}");
    private static final String SHA = "([0-9a-f]{64})";
    private final Path root;
    private final BlobStore blobs;
    private final DerivedStore derived;
    private final List<Area> areas;
    private final Object device;
    private final Object rootKey;
    private final Map<Path, Object> anchors = new TreeMap<>();

    public GcInventory(PnasProperties props, BlobStore blobs, DerivedStore derived) throws IOException {
        root = absolute(props.dataDir());
        this.blobs = blobs;
        this.derived = derived;
        var initial = attributes(root);
        device = initial.get("dev");
        rootKey = initial.get("fileKey");
        for (String base : List.of("blobs", "derived", "derived/thumbs")) {
            Path directory = root.resolve(base);
            anchors.put(directory, attributes(directory).get("fileKey"));
        }
        areas = List.of(new Area("BLOB", root.resolve("blobs"), Pattern.compile(SHA), true),
            new Area("THUMB", root.resolve("derived/thumbs"), Pattern.compile(SHA + "-(256|512)\\.jpg"), true),
            new Area("POSTER", root.resolve("derived/posters"), Pattern.compile(SHA + "\\.jpg"), false),
            new Area("HLS", root.resolve("derived/transcode"), Pattern.compile(SHA), false));
    }

    private static Path absolute(Path p) { return p.toAbsolutePath().normalize(); }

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

    void verifySource() throws IOException {
        if (root.getParent() == null || !rootKey.equals(checked(root).get("fileKey")) || !root.equals(root.toRealPath())) {
            throw new IOException("源数据根已变化");
        }
        requireDirectory(root.resolve("derived"));
        for (Area area : areas) {
            try {
                requireDirectory(area.base());
            } catch (NoSuchFileException missing) {
                if (area.required()) throw missing;
            }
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
    }

    private void requireDirectory(Path path) throws IOException {
        var attr = checked(path);
        if (!Boolean.TRUE.equals(attr.get("isDirectory"))
                || (anchors.containsKey(path) && !attr.get("fileKey").equals(anchors.get(path)))) {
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
        if (!file.equals(path(key))) return null;
        try {
            return current(key);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path path(ObjectKey key) {
        String sha = key.sha();
        if (!sha.matches(SHA)) throw new IllegalArgumentException("非法对象哈希");
        return absolute(switch (key.kind()) {
            case "BLOB" -> blobs.blobPath(sha);
            case "THUMB" -> derived.thumbPath(sha, Integer.parseInt(key.variant()));
            case "POSTER" -> derived.posterPath(sha);
            case "HLS" -> derived.transcodeDir(sha);
            default -> throw new IllegalArgumentException("未知存储类型");
        });
    }

    PhysicalObject current(ObjectKey key) throws IOException {
        Snapshot snapshot = inspect(key);
        return snapshot == null ? null : snapshot.object();
    }

    private Snapshot inspect(ObjectKey key) throws IOException {
        Path file = path(key);
        try {
            Path parent = root;
            for (Path part : root.relativize(file.getParent())) {
                parent = parent.resolve(part);
                if (!Boolean.TRUE.equals(checked(parent).get("isDirectory"))) return null;
            }
            Map<Path, Map<String, Object>> entries = new TreeMap<>();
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
                entries.keySet().stream().sorted(Comparator.reverseOrder()).toList());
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
    boolean delete(PhysicalObject expected) throws IOException {
        verifySource();
        Snapshot latest = inspect(expected.key());
        if (latest == null || !expected.equals(latest.object())) return false;
        for (Path entry : latest.children()) Files.delete(entry);
        return true;
    }
}
