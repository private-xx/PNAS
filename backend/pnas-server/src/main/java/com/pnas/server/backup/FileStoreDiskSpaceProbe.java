package com.pnas.server.backup;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

@Component
class FileStoreDiskSpaceProbe implements DiskSpaceProbe {
    @Override
    public long usableBytes(Path path) throws IOException {
        for (Path existing = path.toAbsolutePath().normalize(); existing != null; existing = existing.getParent()) {
            try {
                Files.readAttributes(existing, BasicFileAttributes.class);
                return Files.getFileStore(existing).getUsableSpace();
            } catch (NoSuchFileException e) {
                // 目标可能尚未创建，继续检查其父目录所在的文件系统。
            }
        }
        throw new NoSuchFileException(path.toString());
    }
}
