package com.pnas.server.backup.outbound;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Component
class OutboundPaths {
    private final Path source;
    private final OutboundBackupTargetRepository targets;

    OutboundPaths(PnasProperties properties, OutboundBackupTargetRepository targets) {
        this.source = properties.dataDir().toAbsolutePath();
        this.targets = targets;
    }

    Path validate(String path, UUID targetId) {
        if (path == null || path.isBlank()) throw badPath("备份目标路径必填");
        try {
            Path candidate = Path.of(path);
            if (!candidate.isAbsolute()) throw badPath("备份目标路径必须是绝对路径");
            for (Path part : candidate) {
                if (part.toString().equals("..")) throw badPath("备份目标路径不可包含 ..");
            }
            Path normalized = canonical(candidate.normalize());
            if (Files.exists(normalized, NOFOLLOW_LINKS) && !Files.isDirectory(normalized, NOFOLLOW_LINKS)) {
                throw badPath("备份目标路径必须是目录");
            }
            if (overlaps(normalized, canonical(source))) {
                throw badPath("备份目标与源数据目录重叠");
            }
            for (var existing : targets.findAll()) {
                if (!existing.getId().equals(targetId)
                    && overlaps(normalized, canonical(Path.of(existing.getPath())))) {
                    throw badPath("备份目标与已有目标目录重叠");
                }
            }
            return normalized;
        } catch (IOException | InvalidPathException e) {
            throw badPath("无法解析备份目标路径");
        }
    }

    // 允许配置尚未创建的目录，同时解析已存在祖先中的符号链接。
    private static Path canonical(Path path) throws IOException {
        try {
            Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            Path parent = path.getParent();
            if (parent == null) throw e;
            Path realParent = canonical(parent);
            if (Files.exists(realParent, NOFOLLOW_LINKS) && !Files.isDirectory(realParent, NOFOLLOW_LINKS)) {
                throw new IOException("路径的上级不是目录");
            }
            return realParent.resolve(path.getFileName());
        }
        return path.toRealPath();
    }

    private static boolean overlaps(Path a, Path b) {
        return a.startsWith(b) || b.startsWith(a);
    }

    private static BusinessException badPath(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, message);
    }
}
