package com.pnas.server.backup.outbound;

import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.PnasProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class PgDumpDatabaseDumperTest {
    @TempDir Path temp;

    @Test
    void passesSnapshotAndConnectionAsArgumentsAndHashesCompressedStdout() throws Exception {
        Path output = temp.resolve("db.sql.gz");
        var dumper = dumper("""
            test "$PGPASSWORD" = 'test-private-password' || exit 12
            printf '%s\n' "$0" "$@"
            """, "jdbc:postgresql://[::1]:5434/nas%20test?sslmode=require");

        var result = dumper.dump("exported-snapshot", "nas.app", output);
        assertThat(result.bytes()).isEqualTo(Files.size(output));
        assertThat(result.sha256()).isEqualTo(Sha256.hex(Files.readAllBytes(output)));
        try (var stream = new GZIPInputStream(Files.newInputStream(output))) {
            assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines().toList())
                .containsExactly("configured-argument", "--format=plain", "--no-owner", "--no-acl",
                    "--exclude-table-data=\"nas.app\".gc_source", "--snapshot=exported-snapshot",
                    "-h", "::1", "-p", "5434", "-U", "test-user", "-d", "nas test");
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

        assertThatThrownBy(() -> dumper.dump("exported-snapshot", "nas.app", output))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("17")
            .hasMessageNotContaining("test-private-password")
            .hasNoCause();
        assertThat(output).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sleep 10; :", "exec 1>&- 2>&-; sleep 10; :"})
    void timesOutWithOpenOrClosedOutputStreamsAndDeletesPartialFile(String waitCommand) {
        Path output = temp.resolve("db.sql.gz");
        var source = new MapConfigurationPropertySource(Map.of(
            "backup.pg-dump-command[0]", "/bin/sh", "backup.pg-dump-command[1]", "-c",
            "backup.pg-dump-command[2]", "printf 'partial stdout'; " + waitCommand,
            "backup.pg-dump-timeout-seconds", "1"));
        var backup = new Binder(source).bind("backup", PnasProperties.Backup.class).get();
        var dumper = new PgDumpDatabaseDumper(backup, "jdbc:postgresql://localhost/test", "test-user", "test-private-password");

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertThatThrownBy(() -> dumper.dump("exported-snapshot", "nas.app", output))
                .isInstanceOf(PgDumpDatabaseDumper.DumpFailure.class)
                .hasMessage("pg_dump 执行超时（超过 1 秒）")
                .hasNoCause();
            assertThat(output).doesNotExist();
        });
    }

    @ParameterizedTest
    @MethodSource("connectionOverrides")
    void keepsExplicitConnectionOptionsAndDefaultsOnlyTheMissingOnes(List<String> overrides) throws Exception {
        Path output = temp.resolve("db.sql.gz");
        var dumper = dumper("printf '%s\\n' \"$@\"", "jdbc:postgresql://mapped-host:15432/test", overrides);

        dumper.dump("exported-snapshot", "nas.app", output);
        try (var stream = new GZIPInputStream(Files.newInputStream(output))) {
            var args = new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
            assertThat(args.subList(0, overrides.size())).isEqualTo(overrides);
            if (overrides.toString().contains("container-host")) {
                assertThat(args).doesNotContain("mapped-host");
            } else {
                assertThat(args).containsSubsequence("-h", "mapped-host");
            }
            if (overrides.toString().contains("5432")) {
                assertThat(args).doesNotContain("15432");
            } else {
                assertThat(args).containsSubsequence("-p", "15432");
            }
        }
    }

    static List<List<String>> connectionOverrides() {
        return List.of(List.of("-h", "container-host", "-p", "5432"), List.of("--host", "container-host"),
            List.of("--port", "5432"), List.of("--host=container-host", "--port=5432"));
    }

    private PgDumpDatabaseDumper dumper(String script, String url) {
        return dumper(script, url, List.of());
    }

    private PgDumpDatabaseDumper dumper(String script, String url, List<String> extraArgs) {
        var command = new ArrayList<>(List.of("sh", "-c", script, "configured-argument"));
        command.addAll(extraArgs);
        var backup = new PnasProperties.Backup(command, 60000, 1073741824, 168, 300000, 1800);
        return new PgDumpDatabaseDumper(backup, url, "test-user", "test-private-password");
    }
}
