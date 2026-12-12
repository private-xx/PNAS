package com.pnas.server.backup.outbound;

import java.io.IOException;
import java.nio.file.Path;

public interface DatabaseDumper {
    record DumpResult(long bytes, String sha256) {}

    DumpResult dump(String snapshotId, String sourceSchema, Path outputGzipFile) throws IOException;
}
