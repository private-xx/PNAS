package com.pnas.server.stream;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class HlsFiles {

    static final String MASTER = "master.m3u8";
    static final String INDEX = "index.m3u8";
    static final Pattern PROFILE = Pattern.compile("720p|480p|source");
    static final Pattern SEGMENT = Pattern.compile("seg_[0-9]{5,}\\.ts");
    static final Pattern VARIANT_URI = Pattern.compile("(?:" + PROFILE.pattern() + ")/index\\.m3u8");

    private HlsFiles() {}

    static List<String> validate(Path root) throws IOException {
        List<String> variants = uris(root.resolve(MASTER));
        if (variants.isEmpty() || variants.stream().distinct().count() != variants.size()) {
            throw new IOException("HLS 主清单缺少有效档位");
        }
        for (String uri : variants) {
            if (!VARIANT_URI.matcher(uri).matches()) throw new IOException("HLS 档位路径无效");
            Path playlist = root.resolve(uri);
            if (!Files.isDirectory(playlist.getParent(), NOFOLLOW_LINKS)) {
                throw new IOException("HLS 档位目录不存在");
            }
            for (String segment : segments(playlist)) {
                if (!nonEmpty(playlist.resolveSibling(segment))) throw new IOException("HLS 分片缺失或为空");
            }
        }
        return variants.stream().map(uri -> uri.substring(0, uri.indexOf('/'))).toList();
    }

    static List<String> segments(Path playlist) throws IOException {
        if (!nonEmpty(playlist)) throw new IOException("HLS 变体清单缺失或为空");
        List<String> lines = Files.readAllLines(playlist);
        List<String> segments = uriLines(lines);
        if (lines.isEmpty() || !lines.getFirst().equals("#EXTM3U") || !lines.contains("#EXT-X-ENDLIST")
            || segments.isEmpty() || segments.stream().anyMatch(name -> !SEGMENT.matcher(name).matches())) {
            throw new IOException("HLS 变体清单不完整");
        }
        return segments;
    }

    static boolean nonEmpty(Path path) throws IOException {
        return Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) > 0;
    }

    private static List<String> uris(Path playlist) throws IOException {
        if (!nonEmpty(playlist)) throw new IOException("HLS 主清单缺失或为空");
        List<String> lines = Files.readAllLines(playlist);
        if (lines.isEmpty() || !lines.getFirst().equals("#EXTM3U")) throw new IOException("HLS 主清单无效");
        return uriLines(lines);
    }

    private static List<String> uriLines(List<String> lines) {
        return lines.stream().map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith("#")).toList();
    }
}
