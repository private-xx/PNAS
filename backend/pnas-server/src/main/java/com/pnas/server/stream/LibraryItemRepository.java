package com.pnas.server.stream;

import com.pnas.server.stream.domain.LibraryItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LibraryItemRepository extends JpaRepository<LibraryItem, UUID> {

    String ACTIVE_TREE = """
        with recursive tree(id) as (
            select id from nodes where id = :rootId and trashed_at is null
            union
            select node.id from nodes node join tree on node.parent_id = tree.id
            where node.trashed_at is null
        )
        """;

    interface ScanFile {
        UUID getId();
        String getName();
        String getMimeType();
        boolean getHidden();
    }

    interface AssetSummary {
        UUID getNodeId();
        Long getDurationMs();
        boolean getHasThumb();
        String getTranscodeStatus();
    }

    /** 同一快照区分活动文件、仍在库范围内的回收资料和已移出的条目。隐藏项不读取版本。 */
    @Query(value = """
        with recursive tree(id, hidden) as (
            select id, not :rootActive or trashed_at is not null from nodes where id = :rootId
            union
            select n.id, t.hidden or n.trashed_at is not null from tree t join nodes n on n.parent_id = t.id
        )
        select node.id, node.name, version.mime_type as "mimeType", false as hidden
        from tree join nodes node on node.id = tree.id
        left join lateral (
            select file.mime_type from file_versions file where file.node_id = node.id
            order by file.version_no desc limit 1
        ) version on true
        where not tree.hidden and node.kind = 'FILE'
        union all
        select item.node_id, null, null, true from tree join library_items item on item.node_id = tree.id
        where tree.hidden and item.library_id = :libraryId and (item.manual_override or item.poster_sha is not null)
        """, nativeQuery = true)
    List<ScanFile> findFilesToScan(UUID libraryId, UUID rootId, boolean rootActive);

    @Query(value = ACTIVE_TREE + """
        select item.* from library_items item join tree on tree.id = item.node_id
        where item.library_id = :libraryId and strpos(lower(item.title), lower(:term)) > 0
        order by item.title, item.id
        """, nativeQuery = true)
    List<LibraryItem> findActiveItems(UUID libraryId, UUID rootId, String term);

    @Query(value = """
        select node.id as "nodeId", coalesce(transcode.duration_ms, media.duration_ms) as "durationMs",
               coalesce(media.thumb_status = 'READY', false) as "hasThumb",
               transcode.status as "transcodeStatus"
        from nodes node
        left join lateral (
            select file.id from file_versions file where file.node_id = node.id
            order by file.version_no desc limit 1
        ) version on true
        left join media_assets media on media.file_version_id = version.id
        left join transcode_assets transcode on transcode.file_version_id = version.id
        where node.id in (:nodeIds)
        """, nativeQuery = true)
    List<AssetSummary> findAssetSummaries(Collection<UUID> nodeIds);

    Optional<LibraryItem> findByIdAndLibraryId(UUID id, UUID libraryId);

    List<LibraryItem> findAllByLibraryId(UUID libraryId);
}
