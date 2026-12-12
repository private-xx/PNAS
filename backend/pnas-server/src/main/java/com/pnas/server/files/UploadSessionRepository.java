package com.pnas.server.files;

import com.pnas.server.files.domain.UploadSession;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UploadSessionRepository extends JpaRepository<UploadSession, UUID> {

    @Query(value = """
        select id from (select id from upload_sessions where state='OPEN' and last_activity_at<=:cutoff
            order by last_activity_at,id limit :limit) idle order by id
        """, nativeQuery = true)
    List<UUID> idle(Instant cutoff, int limit);

    /** 与上传完成同序：树锁之后先按 UUID 锁整批目标节点，再按 UUID 锁会话。 */
    @Query(value = """
        select n.id from nodes n where exists (
            select 1 from upload_sessions s where s.id in (:ids) and s.state='OPEN'
                and (n.id=s.dest_parent_id or (n.parent_id=s.dest_parent_id and n.name=s.filename and n.trashed_at is null))
        ) order by n.id for update of n
        """, nativeQuery = true)
    List<UUID> lockIdleDestinations(List<UUID> ids);

    /** 只投影确定锁范围所需的字段，避免锁会话前把未加锁的实体放进一级缓存。 */
    interface LockHint {
        String getState();
        UUID getParentId();
        String getFilename();
        UUID getCompletedNodeId();
    }

    @Query("""
        select s.state as state, s.destParent.id as parentId, s.filename as filename, s.completedNodeId as completedNodeId
        from UploadSession s where s.id = :id and s.user.id = :actorId
        """)
    Optional<LockHint> lockHint(@Param("id") UUID id, @Param("actorId") UUID actorId);

    @Query(value = """
        select id from nodes where id = :parentId
            or (parent_id = :parentId and name = :name and trashed_at is null)
        order by id for update
        """, nativeQuery = true)
    List<UUID> lockDestination(@Param("parentId") UUID parentId, @Param("name") String name);

    /** 已完成会话只锁原文件和它现在的父目录，旧名不参与定位。 */
    @Query(value = """
        select id from nodes where id = :nodeId or id = (select parent_id from nodes where id = :nodeId)
        order by id for update
        """, nativeQuery = true)
    List<UUID> lockResult(@Param("nodeId") UUID nodeId);

    @Query(value = NodeRepository.TRASH_TREE + """
        select s.state from upload_sessions s join tree t on s.dest_parent_id=t.id order by s.id for update of s
        """, nativeQuery = true)
    List<String> lockTreeSessions(@Param("rootId") UUID rootId);

    @Modifying
    @Query(value = NodeRepository.TRASH_TREE + """
        delete from upload_sessions where dest_parent_id in (select id from tree) and state in ('COMPLETE','CANCELLED')
        """, nativeQuery = true)
    int deleteTerminalTreeSessions(@Param("rootId") UUID rootId);

    /** 行级悲观锁:串行化同一会话的 complete,避免并发下创建重复版本。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from UploadSession s where s.id = :id")
    Optional<UploadSession> findByIdForUpdate(@Param("id") UUID id);
}
