package com.pnas.server.backup.outbound;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.pnas.server.blobstore.BlobStore;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.blobstore.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

@Component
class OutboundSnapshotStore {
    private static final Logger log = LoggerFactory.getLogger(OutboundSnapshotStore.class);
    private static final String DB_FILE = "db.sql.gz";
    private static final String MANIFEST_FILE = "manifest.json";
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SNAPSHOT_ID = Pattern.compile(
        "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}-[0-9]{2}-[0-9]{2}\\.[0-9]{3}Z_[0-9a-f]{8}");
    private static final DateTimeFormatter SNAPSHOT_TIME =
        DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH-mm-ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final MaintenanceLock maintenance;
    private final DataSource dataSource;
    private final DatabaseDumper dumper;
    private final BlobStore source;
    private final ObjectMapper json;
    private final ObjectReader manifestReader;

    OutboundSnapshotStore(DataSource dataSource, DatabaseDumper dumper, BlobStore source, ObjectMapper json,
                          MaintenanceLock maintenance) {
        this.maintenance = maintenance;
        this.dataSource = dataSource;
        this.dumper = dumper;
        this.source = source;
        this.json = json;
        this.manifestReader = json.reader()
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    record Blob(String sha256, long sizeBytes) {}

    record Manifest(int formatVersion, String snapshotId, String createdAt, String dbFile,
                    long dbBytes, String dbSha256, int blobCount, List<Blob> blobs) {}

    record DatabaseSnapshot(DatabaseDumper.DumpResult dump, List<Blob> blobs) {}

    /** 消息仅由本模块用固定文本及已验证的哈希构造，可用于审计与通知。 */
    static final class BackupFailure extends IOException {
        BackupFailure(String message) {
            super(message);
        }
    }

    void publish(Path root, int retention, OutboundBackupRun run) throws IOException {
        Files.createDirectories(root);
        Path tmp = directory(root.resolve(".tmp"));
        Path snapshots = directory(root.resolve("snapshots"));
        Path pool = directory(root.resolve("blobs"));
        Instant createdAt = Instant.now();
        String id = nextSnapshotId(snapshots, createdAt);
        Path staging = Files.createDirectory(tmp.resolve("snap-" + id));
        try {
            DatabaseSnapshot db;
            // 导出事务提交后仍要读取源块；目标端发布、轮转不占用源端保护。
            try (var lease = maintenance.shared()) {
                db = exportDatabase(staging.resolve(DB_FILE));
                run.recordDatabase(db.dump().bytes(), db.blobs().size());
                for (Blob blob : db.blobs()) {
                    syncBlob(pool, tmp, blob, run);
                }
            }
            json.writeValue(staging.resolve(MANIFEST_FILE).toFile(), new Manifest(1, id, createdAt.toString(), DB_FILE,
                db.dump().bytes(), db.dump().sha256(), db.blobs().size(), db.blobs()));
            Files.move(staging, snapshots.resolve(id), ATOMIC_MOVE);
            run.recordPublication(id);
        } catch (IOException | RuntimeException e) {
            try {
                deleteTree(staging);
            } catch (IOException cleanup) {
                log.warn("出站备份临时目录清理失败 target={} snapshot={}", run.getTargetId(), id);
            }
            throw e;
        }
        rotateAndCollect(snapshots, pool, tmp, retention, run);
    }

    private DatabaseSnapshot exportDatabase(Path output) throws IOException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setReadOnly(true);
            conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            conn.setAutoCommit(false);
            try {
                String snapshotId;
                String sourceSchema;
                try (var statement = conn.createStatement();
                     var rows = statement.executeQuery("""
                         select pg_export_snapshot(), n.nspname
                         from pg_class c join pg_namespace n on n.oid=c.relnamespace
                         where c.oid='gc_source'::regclass
                         """)) {
                    if (!rows.next()) throw new BackupFailure("PostgreSQL 未返回快照 ID");
                    snapshotId = rows.getString(1);
                    sourceSchema = rows.getString(2);
                }
                List<Blob> blobs = readBlobs(conn);
                DatabaseDumper.DumpResult dump;
                try {
                    dump = dumper.dump(snapshotId, sourceSchema, output);
                } catch (PgDumpDatabaseDumper.DumpFailure e) {
                    throw new BackupFailure(e.getMessage());
                } catch (IOException | RuntimeException e) {
                    throw new BackupFailure("数据库快照导出失败");
                }
                conn.commit();
                return new DatabaseSnapshot(dump, blobs);
            } catch (IOException | SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new BackupFailure("无法读取 PostgreSQL 导出快照");
        }
    }

    private static List<Blob> readBlobs(Connection conn) throws SQLException, BackupFailure {
        List<Blob> blobs = new ArrayList<>();
        try (var statement = conn.createStatement()) {
            statement.setFetchSize(1000);
            try (var rows = statement.executeQuery("""
                select distinct vc.blob_hash, vc.size_bytes from version_chunks vc order by vc.blob_hash asc
                """)) {
                String previous = null;
                while (rows.next()) {
                    String hash = rows.getString(1);
                    long size = rows.getLong(2);
                    if (!HASH.matcher(hash).matches() || size < 0 || hash.equals(previous)) {
                        throw new BackupFailure("PostgreSQL 快照的块清单包含无效哈希或大小");
                    }
                    blobs.add(new Blob(hash, size));
                    previous = hash;
                }
            }
        }
        return blobs;
    }

    private void syncBlob(Path pool, Path tmp, Blob blob, OutboundBackupRun run) throws IOException {
        String sha = blob.sha256();
        Path shard = directory(pool.resolve(sha.substring(0, 2)));
        Path destination = shard.resolve(sha);
        if (Files.isRegularFile(destination, NOFOLLOW_LINKS) && Files.size(destination) == blob.sizeBytes()) {
            try (var existing = Files.newInputStream(destination, NOFOLLOW_LINKS)) {
                if (copyVerified(existing, OutputStream.nullOutputStream(), blob)) {
                    run.recordSkipped();
                    return;
                }
            }
        }

        Path staging = Files.createTempFile(tmp, "blob-", ".tmp");
        try {
            try (InputStream input = openSource(sha); var output = Files.newOutputStream(staging)) {
                if (!copyVerified(input, output, blob)) {
                    throw new BackupFailure("源块大小或 SHA-256 不匹配：" + sha);
                }
            }
            Files.move(staging, destination, ATOMIC_MOVE, REPLACE_EXISTING);
            run.recordCopied(blob.sizeBytes());
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    private InputStream openSource(String sha) throws BackupFailure {
        try {
            return source.open(sha);
        } catch (IOException e) {
            throw new BackupFailure("无法读取源块：" + sha);
        }
    }

    private static boolean copyVerified(InputStream input, OutputStream output, Blob blob) throws IOException {
        var digest = Sha256.newDigest();
        long bytes = new DigestInputStream(input, digest).transferTo(output);
        return bytes == blob.sizeBytes() && HexFormat.of().formatHex(digest.digest()).equals(blob.sha256());
    }

    private static String nextSnapshotId(Path snapshots, Instant at) throws IOException {
        List<Path> existing = publishedSnapshots(snapshots);
        if (!existing.isEmpty()) {
            String latest = existing.getFirst().getFileName().toString();
            Instant last = Instant.from(SNAPSHOT_TIME.parse(latest.substring(0, latest.indexOf('_'))));
            if (!at.isAfter(last.plusMillis(1))) at = last.plusMillis(1);
        }
        return SNAPSHOT_TIME.format(at) + "_" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static List<Path> publishedSnapshots(Path snapshots) throws IOException {
        var published = new ArrayList<Path>();
        try (var entries = Files.list(snapshots)) {
            for (Path path : (Iterable<Path>) entries::iterator) {
                if (SNAPSHOT_ID.matcher(path.getFileName().toString()).matches()
                    && Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS).isDirectory()) {
                    published.add(path);
                }
            }
        }
        published.sort(Comparator.reverseOrder());
        return published;
    }

    private void rotateAndCollect(Path snapshots, Path pool, Path tmp, int retention,
                                  OutboundBackupRun run) throws IOException {
        List<Path> published = publishedSnapshots(snapshots);
        int kept = Math.min(retention, published.size());
        for (Path obsolete : published.subList(kept, published.size())) {
            Path retired = Files.createTempDirectory(tmp, "prune-");
            try {
                Files.move(obsolete, retired.resolve(obsolete.getFileName()), ATOMIC_MOVE);
                run.recordPruned();
            } finally {
                deleteTree(retired);
            }
        }

        Set<String> protectedHashes = new HashSet<>();
        for (Path snapshot : published.subList(0, kept)) {
            try {
                protectedHashes.addAll(readProtectedHashes(snapshot));
            } catch (IOException | RuntimeException e) {
                log.warn("出站备份保留清单无效，跳过目标块 GC target={} snapshot={}",
                    run.getTargetId(), snapshot.getFileName());
                return;
            }
        }
        try (var shards = Files.list(pool)) {
            for (Path shard : shards.filter(path -> path.getFileName().toString().matches("[0-9a-f]{2}"))
                .filter(path -> Files.isDirectory(path, NOFOLLOW_LINKS)).toList()) {
                try (var entries = Files.list(shard)) {
                    for (Path path : (Iterable<Path>) entries::iterator) {
                        String sha = path.getFileName().toString();
                        if (HASH.matcher(sha).matches() && sha.startsWith(shard.getFileName().toString())
                            && !protectedHashes.contains(sha) && Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                            Files.deleteIfExists(path);
                        }
                    }
                }
            }
        }
    }

    private Set<String> readProtectedHashes(Path snapshot) throws IOException {
        JsonNode manifest;
        try (var input = Files.newInputStream(snapshot.resolve(MANIFEST_FILE), NOFOLLOW_LINKS)) {
            manifest = manifestReader.readTree(input);
        }
        JsonNode blobs = manifest.path("blobs");
        requireManifest(manifest.path("formatVersion").isInt() && manifest.path("formatVersion").intValue() == 1
            && snapshot.getFileName().toString().equals(manifest.path("snapshotId").asText())
            && manifest.path("createdAt").isTextual() && DB_FILE.equals(manifest.path("dbFile").asText())
            && validSize(manifest.path("dbBytes")) && validHash(manifest.path("dbSha256"))
            && blobs.isArray() && validSize(manifest.path("blobCount")) && manifest.path("blobCount").asLong() == blobs.size());
        Instant.parse(manifest.path("createdAt").asText());
        Set<String> hashes = new HashSet<>();
        for (JsonNode blob : blobs) {
            JsonNode sha = blob.path("sha256");
            requireManifest(validHash(sha) && validSize(blob.path("sizeBytes")) && hashes.add(sha.textValue()));
        }
        return hashes;
    }

    private static boolean validHash(JsonNode hash) {
        return hash.isTextual() && HASH.matcher(hash.textValue()).matches();
    }

    private static boolean validSize(JsonNode size) {
        return size.isIntegralNumber() && size.canConvertToLong() && size.longValue() >= 0;
    }

    private static void requireManifest(boolean valid) throws IOException {
        if (!valid) throw new IOException("快照清单字段无效");
    }

    private static Path directory(Path path) throws IOException {
        try {
            return Files.createDirectory(path);
        } catch (FileAlreadyExistsException e) {
            if (Files.isDirectory(path, NOFOLLOW_LINKS)) return path;
            throw e;
        }
    }

    private static void deleteTree(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
