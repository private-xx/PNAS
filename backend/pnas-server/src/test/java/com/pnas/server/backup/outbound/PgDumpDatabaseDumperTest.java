package com.pnas.server.backup.outbound;

import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.PnasProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PgDumpDatabaseDumperTest {
    @TempDir Path temp;

    @Test
    void passesSnapshotAndConnectionAsArgumentsAndHashesCompressedStdout() throws Exception {
        Path output = temp.resolve("db.sql.gz");
        var dumper = dumper("""
            test "$PGPASSWORD" = 'test-private-password' || exit 12
            printf '%s\n' "$0" "$@"
            """, "jdbc:postgresql://[::1]:5434/nas%20test?sslmode=require");

        var result = dumper.dump("exported-snapshot", output);
        assertThat(result.bytes()).isEqualTo(Files.size(output));
        assertThat(result.sha256()).isEqualTo(Sha256.hex(Files.readAllBytes(output)));
        try (var stream = new GZIPInputStream(Files.newInputStream(output))) {
            assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines().toList())
                .containsExactly("configured-argument", "--format=plain", "--no-owner", "--no-acl",
                    "--snapshot=exported-snapshot", "-h", "::1", "-p", "5434", "-U", "test-user", "-d", "nas test");
        }
    }

    @Test
    void failingProcessDrainsStderrRemovesPartialFileAndHidesSensitiveOutput() {
        Path output = temp.resolve("db.sql.gz");
        var dumper = dumper("""
            printf 'partial stdout'
            printf '%s' "$PGPASSWORD" >&2
            dd if=/dev/zero bs=1024 count=512 >&2 2>/dev/null
            exit 17
            """, "jdbc:postgresql://localhost/test");

        assertThatThrownBy(() -> dumper.dump("exported-snapshot", output))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("17")
            .hasMessageNotContaining("test-private-password")
            .hasNoCause();
        assertThat(output).doesNotExist();
    }

    private PgDumpDatabaseDumper dumper(String script, String url) {
        var backup = new PnasProperties.Backup(List.of("sh", "-c", script, "configured-argument"), 60000, 1073741824);
        return new PgDumpDatabaseDumper(backup, url, "test-user", "test-private-password");
    }
}
