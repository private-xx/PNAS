package com.pnas.server.blobstore;

import com.pnas.server.blobstore.GcInventory.ObjectKey;
import com.pnas.server.blobstore.GcInventory.PhysicalObject;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/** 只有在排他保护、全新事务中才能推进证据。每轮用新标识，包括同一个任务的重试。 */
@Component
@RequiredArgsConstructor
public class GcCandidates {
    private final JdbcTemplate jdbc;

    /** GIN 查询只对形状正确的哈希映射有意义。不能把旧行损坏或已收顺序缺失误判为无引用。 */
    void verifyOpenReferences() {
        if (jdbc.queryForObject("""
            select exists(select 1 from upload_sessions s where state='OPEN' and (
                jsonb_typeof(s.chunk_hashes)<>'object' or jsonb_typeof(s.received_chunks)<>'array'
                or exists(select 1 from jsonb_each(s.chunk_hashes) h where jsonb_typeof(h.value)<>'string'
                    or (h.value #>> '{}') !~ '^[0-9a-f]{64}$')
                or exists(select 1 from jsonb_array_elements_text(s.received_chunks) seq
                    where not jsonb_exists(s.chunk_hashes,seq.value))))
            """, Boolean.class)) throw new IllegalStateException("上传引用不完整");
    }

    public boolean referenced(ObjectKey key) {
        String sha = key.sha();
        return switch (key.kind()) {
            case "BLOB" -> jdbc.queryForObject("""
                select exists(select 1 from version_chunks where blob_hash=?) or exists(
                    select 1 from upload_sessions where state='OPEN'
                      and jsonb_path_query_array(chunk_hashes, '$.*') @> jsonb_build_array(?::text))
                """, Boolean.class, sha, sha);
            case "HLS", "THUMB" -> jdbc.queryForObject(
                "select exists(select 1 from file_versions where manifest_sha256=?)", Boolean.class, sha);
            case "POSTER" -> jdbc.queryForObject(
                "select exists(select 1 from library_items where poster_sha=?)", Boolean.class, sha);
            default -> throw new IllegalArgumentException("未知存储类型");
        };
    }

    public void invalidate(ObjectKey key) {
        jdbc.update("delete from gc_candidates where kind=? and sha=? and variant=?",
            key.kind(), key.sha(), key.variant());
    }

    void invalidateEpoch() {
        jdbc.update("update gc_epoch set epoch=gen_random_uuid()");
    }

    private static Timestamp cutoff(Instant now) {
        return Timestamp.from(now.minus(24, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS));
    }

    boolean observe(PhysicalObject object, UUID scan, Instant now) {
        var key = object.key();
        // PostgreSQL 只保留微秒，首次时间向上取整，绝不提前到期。
        var first = now.plusNanos(999).truncatedTo(ChronoUnit.MICROS);
        return jdbc.queryForObject("""
            insert into gc_candidates as c(kind,sha,variant,identity,bytes,first_seen,first_scan,last_scan,epoch)
            values (?,?,?,?,?,?,?,?,(select epoch from gc_epoch)) on conflict (kind,sha,variant) do update set
              epoch=excluded.epoch,
              last_scan=excluded.last_scan, identity=excluded.identity, bytes=excluded.bytes,
              first_seen=case when (c.epoch,c.identity,c.bytes)=(excluded.epoch,excluded.identity,excluded.bytes)
                              then c.first_seen else excluded.first_seen end,
              first_scan=case when (c.epoch,c.identity,c.bytes)=(excluded.epoch,excluded.identity,excluded.bytes)
                              then c.first_scan else excluded.first_scan end
            returning first_scan<>? and first_seen<=?
            """, Boolean.class, key.kind(), key.sha(), key.variant(), object.identity(), object.bytes(),
            Timestamp.from(first), scan, scan, scan, cutoff(now));
    }

    record Evidence(ObjectKey key, String identity, long bytes) {
        boolean matches(PhysicalObject file) {
            return file != null && identity.equals(file.identity()) && bytes == file.bytes();
        }
    }

    List<Evidence> due(UUID scan, Instant now, int limit) {
        return jdbc.query("""
            select kind,sha,variant,identity,bytes from gc_candidates
            where last_scan=? and first_scan<>? and first_seen<=? and epoch=(select epoch from gc_epoch)
            order by first_seen,kind,sha,variant limit ? for update
            """, (rs, n) -> new Evidence(new ObjectKey(rs.getString(1), rs.getString(2), rs.getString(3)),
                rs.getString(4), rs.getLong(5)), scan, scan, cutoff(now), limit);
    }

    int forgetUnseen(UUID scan, int limit) {
        return jdbc.update("""
            delete from gc_candidates where ctid in
                (select ctid from gc_candidates where last_scan<>? limit ?)
            """, scan, limit);
    }
}
