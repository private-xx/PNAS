package com.pnas.server.backup;

import java.io.IOException;
import java.nio.file.Path;

public interface DiskSpaceProbe {
    long usableBytes(Path path) throws IOException;
}
