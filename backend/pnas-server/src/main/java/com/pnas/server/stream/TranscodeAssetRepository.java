package com.pnas.server.stream;

import com.pnas.server.stream.domain.TranscodeAsset;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

public interface TranscodeAssetRepository extends JpaRepository<TranscodeAsset, UUID> {

    Optional<TranscodeAsset> findByFileVersionId(UUID fileVersionId);

    @Query(value = "select 1 from pg_advisory_xact_lock(hashtextextended(:key, 0))", nativeQuery = true)
    int lock(String key);

    // FAILED 仍由队列按退避重试，也视为已排队。已标记 DIRECT 的普通任务可能尚未提交队列终态。
    @Query(value = """
        select id from jobs where type = 'stream.transcode' and payload ->> 'versionId' = :versionId
          and state in ('QUEUED', 'RUNNING', 'FAILED')
          and (not :forceOnly or payload ->> 'forceTranscode' = 'true')
        order by next_run_at, id limit 1
        """, nativeQuery = true)
    Optional<UUID> findActiveJob(String versionId, boolean forceOnly);

    @Modifying
    @Query(value = """
        update jobs set payload = jsonb_set(payload, '{forceTranscode}', 'true'::jsonb)
        where id = :jobId and payload ->> 'forceTranscode' is distinct from 'true'
        """, nativeQuery = true)
    int forceJob(UUID jobId);

    @Query(value = """
        select exists(select 1 from jobs where id = :jobId and payload ->> 'forceTranscode' = 'true')
        """, nativeQuery = true)
    boolean isForcedJob(UUID jobId);
}
