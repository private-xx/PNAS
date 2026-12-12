package com.pnas.server.stream;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class HlsFiles {

    static final String MASTER = "master.m3u8";
    static final String INDEX = "index.m3u8";
    static final Pattern PROFILE = Pattern.compile("720p|480p|source");
    static final Pattern SEGMENT = Pattern.compile("seg_[0-9]{5,}\\.ts");
    static final Pattern VARIANT_URI = Pattern.compile("(?:" + PROFILE.pattern() + ")/index\\.m3u8");

    private HlsFiles() {}

    private static final class InvalidPlaylist extends IOException {
        InvalidPlaylist(String message) { super(message); }
    }

    /** GC 只能处理清单精确覆盖的整套发布。先由存储层逐项核验目录、卷和链接，再读取清单。 */
    public static boolean closedPublication(Path root, Set<Path> entries) throws IOException {
        if (!entries.contains(root.resolve(MASTER))) return false;
        Set<Path> expected = new HashSet<>();
        expected.add(root.resolve(MASTER));
        try {
            for (String uri : uris(root.resolve(MASTER))) {
                if (!VARIANT_URI.matcher(uri).matches() || !entries.contains(root.resolve(uri))) return false;
            }
            for (String profile : validate(root)) {
                Path folder = root.resolve(profile);
                expected.add(folder);
                expected.add(folder.resolve(INDEX));
                for (String segment : segments(folder.resolve(INDEX))) expected.add(folder.resolve(segment));
            }
            return expected.equals(entries);
        } catch (InvalidPlaylist invalid) {
            return false;
        }
    }

    public static boolean isProfile(String name) { return PROFILE.matcher(name).matches(); }
    public static boolean isSegment(String name) { return SEGMENT.matcher(name).matches(); }

    static List<String> validate(Path root) throws IOException {
        List<String> variants = uris(root.resolve(MASTER));
        if (variants.isEmpty() || variants.stream().distinct().count() != variants.size()) {
            throw new InvalidPlaylist("HLS 主清单缺少有效档位");
        }
        for (String uri : variants) {
            if (!VARIANT_URI.matcher(uri).matches()) throw new InvalidPlaylist("HLS 档位路径无效");
            Path playlist = root.resolve(uri);
            if (!Files.isDirectory(playlist.getParent(), NOFOLLOW_LINKS)) {
                throw new InvalidPlaylist("HLS 档位目录不存在");
            }
            for (String segment : segments(playlist)) {
                if (!nonEmpty(playlist.resolveSibling(segment))) throw new InvalidPlaylist("HLS 分片缺失或为空");
            }
        }
        return variants.stream().map(uri -> uri.substring(0, uri.indexOf('/'))).toList();
    }

    static List<String> segments(Path playlist) throws IOException {
        if (!nonEmpty(playlist)) throw new InvalidPlaylist("HLS 变体清单缺失或为空");
        List<String> lines = Files.readAllLines(playlist);
        List<String> segments = uriLines(lines);
        if (lines.isEmpty() || !lines.getFirst().equals("#EXTM3U") || !lines.contains("#EXT-X-ENDLIST")
            || segments.isEmpty() || segments.stream().anyMatch(name -> !SEGMENT.matcher(name).matches())) {
            throw new InvalidPlaylist("HLS 变体清单不完整");
        }
        return segments;
    }

    static boolean nonEmpty(Path path) throws IOException {
        return Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) > 0;
    }

    private static List<String> uris(Path playlist) throws IOException {
        if (!nonEmpty(playlist)) throw new InvalidPlaylist("HLS 主清单缺失或为空");
        List<String> lines = Files.readAllLines(playlist);
        if (lines.isEmpty() || !lines.getFirst().equals("#EXTM3U")) throw new InvalidPlaylist("HLS 主清单无效");
        return uriLines(lines);
    }

    private static List<String> uriLines(List<String> lines) {
        return lines.stream().map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith("#")).toList();
    }
}
