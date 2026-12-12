package com.pnas.server.backup.outbound;

import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.PnasProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

@Component
public class PgDumpDatabaseDumper implements DatabaseDumper {
    private static final int STDERR_LIMIT = 4096;

    private final List<String> command;
    private final long timeoutSeconds;
    private final String url;
    private final String username;
    private final String password;

    @Autowired
    public PgDumpDatabaseDumper(PnasProperties properties, @Value("${spring.datasource.url}") String url,
                               @Value("${spring.datasource.username}") String username,
                               @Value("${spring.datasource.password}") String password) {
        this(properties.backup(), url, username, password);
    }

    PgDumpDatabaseDumper(PnasProperties.Backup properties, String url, String username, String password) {
        this.command = List.copyOf(properties.pgDumpCommand());
        this.timeoutSeconds = properties.pgDumpTimeoutSeconds();
        this.url = url;
        this.username = username;
        this.password = password;
    }

    @Override
    public DumpResult dump(String snapshotId, String sourceSchema, Path outputGzipFile) throws IOException {
        Process process = start(snapshotId, sourceSchema);
        // 看门狗与调用线程争抢结束标记，覆盖管道读取及进程退出等待。
        var finished = new AtomicBoolean();
        var watchdog = Thread.ofPlatform().daemon().name("pg-dump-watchdog").start(() -> {
            try {
                TimeUnit.SECONDS.sleep(timeoutSeconds);
            } catch (InterruptedException e) {
                return;
            }
            if (finished.compareAndSet(false, true)) destroyProcessTree(process);
        });
        var stderr = new FutureTask<>(() -> {
            try (var stream = process.getErrorStream()) {
                byte[] sample = stream.readNBytes(STDERR_LIMIT);
                stream.transferTo(OutputStream.nullOutputStream());
                return sample.length;
            }
        });
        Thread.startVirtualThread(stderr);
        var digest = Sha256.newDigest();
        boolean created = false;
        boolean succeeded = false;
        try {
            try {
                process.getOutputStream().close();
            } catch (IOException e) {
                throw new DumpFailure("无法关闭 pg_dump 的标准输入");
            }
            long bytes;
            try (var file = FileChannel.open(outputGzipFile, CREATE_NEW, WRITE)) {
                created = true;
                try (var gzip = new GZIPOutputStream(new DigestOutputStream(Channels.newOutputStream(file), digest));
                     var stdout = process.getInputStream()) {
                    stdout.transferTo(gzip);
                    gzip.finish();
                    bytes = file.position();
                }
            } catch (IOException e) {
                throw new DumpFailure("无法写入 pg_dump 压缩输出");
            }

            int exit = process.waitFor();
            int stderrBytes = stderr.get();
            if (exit != 0) {
                // 外部进程可把连接凭据写进 stderr，只报告退出码与采样长度。
                throw new DumpFailure("pg_dump 退出码 " + exit + "（stderr 采样 " + stderrBytes + " 字节）");
            }
            succeeded = true;
            return new DumpResult(bytes, HexFormat.of().formatHex(digest.digest()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DumpFailure("pg_dump 已中断");
        } catch (ExecutionException e) {
            throw new DumpFailure("无法读取 pg_dump 诊断输出");
        } finally {
            boolean timedOut = !finished.compareAndSet(false, true);
            if (!timedOut) watchdog.interrupt();
            DumpFailure timeout = timedOut ? new DumpFailure("pg_dump 执行超时（超过 " + timeoutSeconds + " 秒）") : null;
            if (!succeeded || timedOut) {
                if (!timedOut) destroyProcessTree(process);
                if (created) {
                    try {
                        Files.deleteIfExists(outputGzipFile);
                    } catch (IOException e) {
                        var cleanupFailure = new DumpFailure("无法清理 pg_dump 的残余输出");
                        if (timeout == null) throw cleanupFailure;
                        timeout.addSuppressed(cleanupFailure);
                    }
                }
            }
            if (timeout != null) throw timeout;
        }
    }

    private static void destroyProcessTree(Process process) {
        // pg_dump 命令可由 shell 包装，子进程也可能持有 stdout/stderr 管道。
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private Process start(String snapshotId, String sourceSchema) throws IOException {
        var database = DatabaseAddress.parse(url);
        if (command.isEmpty()) throw new DumpFailure("pg_dump 命令未配置");
        var arguments = new ArrayList<>(command);
        // Docker CLI 可按变量名转发环境，参数中仍无密码。
        String executable = arguments.getFirst();
        if (arguments.size() >= 3 && (executable.equals("docker") || executable.endsWith("/docker"))
            && arguments.get(1).equals("exec")) {
            arguments.addAll(2, List.of("--env", "PGPASSWORD"));
        }
        // 保留表定义但不能恢复源卷授权。按标识符引用实际 schema，不能用通配符排除其它同名表。
        String schema = "\"" + sourceSchema.replace("\"", "\"\"") + "\"";
        arguments.addAll(List.of("--format=plain", "--no-owner", "--no-acl",
            "--exclude-table-data=" + schema + ".gc_source", "--snapshot=" + snapshotId));
        if (!hasOption("-h", "--host")) arguments.addAll(List.of("-h", database.host()));
        if (!hasOption("-p", "--port")) arguments.addAll(List.of("-p", Integer.toString(database.port())));
        arguments.addAll(List.of("-U", username, "-d", database.name()));
        try {
            var builder = new ProcessBuilder(arguments);
            builder.environment().put("PGPASSWORD", password);
            return builder.start();
        } catch (IOException | IllegalArgumentException e) {
            throw new DumpFailure("无法启动 pg_dump");
        }
    }

    private boolean hasOption(String shortName, String longName) {
        return command.stream().anyMatch(arg -> arg.equals(shortName) || arg.equals(longName)
            || arg.startsWith(longName + "="));
    }

    // 仅把本类构造的安全诊断交给运行记录。
    static final class DumpFailure extends IOException {
        private DumpFailure(String message) {
            super(message);
        }
    }

    private record DatabaseAddress(String host, int port, String name) {
        static DatabaseAddress parse(String jdbcUrl) throws IOException {
            try {
                if (jdbcUrl.startsWith("jdbc:postgresql://")) {
                    URI uri = URI.create(jdbcUrl.substring("jdbc:".length()));
                    String path = uri.getPath();
                    if (uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null
                        && path != null && path.length() > 1 && path.indexOf('/', 1) < 0
                        && path.indexOf('=') < 0 && (uri.getPort() == -1 || uri.getPort() > 0 && uri.getPort() <= 65535)) {
                        String host = uri.getHost();
                        if (host.startsWith("[")) host = host.substring(1, host.length() - 1);
                        return new DatabaseAddress(host, uri.getPort() == -1 ? 5432 : uri.getPort(), path.substring(1));
                    }
                }
            } catch (IllegalArgumentException e) {
                // JDBC URL 原文可能含凭据。
            }
            throw new DumpFailure("pg_dump 需要标准 PostgreSQL JDBC URL");
        }
    }
}
