package com.pnas.server.media;

import com.pnas.server.media.domain.MediaKind;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 媒体类型判定(spec §5):扩展名与 MIME 双通道;判定为媒体才入库。 */
public final class MediaTypes {

    private static final Set<String> JAVA_IMAGE_EXT =
        Set.of("jpg", "jpeg", "png", "gif", "bmp", "tif", "tiff");
    private static final Set<String> FFMPEG_IMAGE_EXT = Set.of("webp", "heic", "heif", "avif");
    private static final Set<String> VIDEO_EXT =
        Set.of("mp4", "m4v", "mov", "webm", "mkv", "avi");

    // 恢复冲突时在完整文件名后追加标记，编号从 2 起；同一文件可多次重名恢复。
    private static final Pattern RESTORE_SUFFIXES =
        Pattern.compile("(?: \\(restored(?: (?:[2-9]|[1-9][0-9]+))?\\))++");

    private MediaTypes() {}

    /** 非媒体返回 null。 */
    public static MediaKind classify(String filename, String mimeType) {
        String ext = extension(filename);
        String mime = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        if (JAVA_IMAGE_EXT.contains(ext) || FFMPEG_IMAGE_EXT.contains(ext) || mime.startsWith("image/")) {
            return MediaKind.IMAGE;
        }
        if (VIDEO_EXT.contains(ext) || mime.startsWith("video/")) {
            return MediaKind.VIDEO;
        }
        return null;
    }

    public static boolean canThumbnail(MediaKind kind, String filename) {
        return canJavaThumbnail(kind, filename);
    }

    public static boolean canThumbnail(MediaKind kind, String filename, boolean ffmpegEnabled) {
        return canJavaThumbnail(kind, filename) || (ffmpegEnabled && canFfmpegThumbnail(kind, filename));
    }

    public static boolean canJavaThumbnail(MediaKind kind, String filename) {
        return kind == MediaKind.IMAGE && JAVA_IMAGE_EXT.contains(extension(filename));
    }

    public static boolean canFfmpegThumbnail(MediaKind kind, String filename) {
        return kind == MediaKind.VIDEO || (kind == MediaKind.IMAGE && FFMPEG_IMAGE_EXT.contains(extension(filename)));
    }

    static String extension(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        int suffix = filename.indexOf(' ', dot + 1);
        int end = filename.length();
        if (suffix >= 0 && RESTORE_SUFFIXES.matcher(filename).region(suffix, end).matches()) {
            end = suffix;
        }
        return filename.substring(dot + 1, end).toLowerCase(Locale.ROOT);
    }
}
