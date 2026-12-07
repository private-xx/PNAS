package com.pnas.server.stream;

import com.pnas.server.stream.domain.PlaybackProgress;
import com.pnas.server.stream.domain.PlaybackProgressId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface PlaybackProgressRepository extends JpaRepository<PlaybackProgress, PlaybackProgressId> {

    List<PlaybackProgress> findByIdUserIdAndIdNodeIdIn(UUID userId, Collection<UUID> nodeIds);

    @Modifying
    @Query(value = """
        insert into playback_progress (user_id, node_id, position_sec, duration_sec, completed, updated_at)
        values (:userId, :nodeId, :position, :duration, :completed, now())
        on conflict (user_id, node_id) do update set
            position_sec = excluded.position_sec, duration_sec = excluded.duration_sec,
            completed = excluded.completed, updated_at = excluded.updated_at
        """, nativeQuery = true)
    void upsert(UUID userId, UUID nodeId, double position, Double duration, boolean completed);
}
