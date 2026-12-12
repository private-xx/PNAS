package com.pnas.server.files;

import com.pnas.server.files.domain.Node;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface NodeRepository extends JpaRepository<Node, UUID> {
    Optional<Node> findByParentIdAndNameAndTrashedAtIsNull(UUID parentId, String name);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select n from Node n where n.id = :id")
    Optional<Node> findByIdForUpdate(@Param("id") UUID id);

    /**
     * 备份根并发首建:原子插入目录,已存在(未删除)则什么都不做。
     * 冲突目标与 {@code ux_nodes_parent_name} 的部分唯一索引谓词一致。
     */
    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query(value = "insert into nodes(id, parent_id, owner_id, kind, name, size_bytes) " +
        "values (gen_random_uuid(), :parentId, :ownerId, 'DIR', :name, 0) " +
        "on conflict (parent_id, name) where trashed_at is null do nothing", nativeQuery = true)
    int insertDirIfAbsent(@Param("parentId") UUID parentId, @Param("ownerId") UUID ownerId,
                          @Param("name") String name);

    Optional<Node> findByParentIdIsNullAndOwnerIdAndTrashedAtIsNull(UUID ownerId);

    /** 全部未删除的顶层节点(ADMIN 时间线可见性根:每个人的 home 都是顶层)。 */
    List<Node> findByParentIdIsNullAndTrashedAtIsNull();

    /** 列目录(排除回收站)。 */
    List<Node> findByParentIdAndTrashedAtIsNullOrderByNameAsc(UUID parentId);

    /** 树锁下按 UUID 一次锁定活动子树、原父与目标父；外层只返回父先子后的活动子树。 */
    @Query(value = """
        with recursive tree(id, depth, visited) as (
            select id, 0, array[id] from nodes where id = :source and trashed_at is null
            union all
            select c.id, t.depth + 1, t.visited || c.id
            from tree t join nodes c on c.parent_id = t.id
            where c.trashed_at is null and not (c.id = any(t.visited))
        ), targets as (
            select id from tree
            union select parent_id from nodes where id = :source
            union select id from nodes where id = :destination
        ), locked as (
            select n.* from nodes n join targets t on t.id = n.id order by n.id for update of n
        )
        select l.* from locked l join tree t on t.id = l.id order by t.depth, l.id
        """, nativeQuery = true)
    List<Node> lockActiveTree(@Param("source") UUID source, @Param("destination") UUID destination);

    /** 向上追溯，遇到环或断链停止；调用方检查末尾是否为真实根。 */
    String ANCESTORS = """
        with recursive chain(id, parent_id, depth, visited) as (
            select n.id, n.parent_id, 0, array[n.id]
            from nodes n
            where n.id = :nodeId
            union all
            select n.id, n.parent_id, chain.depth + 1, chain.visited || n.id
            from chain
            join nodes n on n.id = chain.parent_id
            where not (n.id = any(chain.visited))
        )
        """;

    @Query(value = ANCESTORS + "select id from chain order by depth", nativeQuery = true)
    List<UUID> findAncestorChainIds(@Param("nodeId") UUID nodeId);

    @Query(value = ANCESTORS + "select n.* from chain c join nodes n on n.id = c.id order by c.depth",
        nativeQuery = true)
    List<Node> findAncestorChain(@Param("nodeId") UUID nodeId);

    /** 包含选中项的库，以及库根在选中目录内的库。从各库根向上找，避免展开大目录。 */
    @Query(value = ANCESTORS + """
        , paths(library_id, id) as (
            select id, root_node_id from libraries
            union
            select p.library_id, n.parent_id from paths p join nodes n on n.id = p.id
            where n.parent_id is not null and n.trashed_at is null
        )
        select id from libraries where root_node_id in (select id from chain)
        union select library_id from paths where id = :nodeId
        """, nativeQuery = true)
    Set<UUID> findAffectedLibraryIds(@Param("nodeId") UUID nodeId);

    /** 先向上判断起点是否已在异属主边界内，再向下传播保护标记。回收节点同样参与。 */
    @Query(value = """
        with recursive roots as (
            select id, parent_id, owner_id from nodes where id in (:starts)
        ), ancestors(start_id, id, parent_id, owner_id, visited) as (
            select id, id, parent_id, owner_id, array[id] from roots
            union all
            select a.start_id, p.id, p.parent_id, p.owner_id, a.visited || p.id
            from ancestors a join nodes p on p.id = a.parent_id
            where not (p.id = any(a.visited))
        ), tree(id, owner_id, protected, visited) as (
            select n.id, n.owner_id, exists (
                select 1 from ancestors a where a.start_id = n.id and a.owner_id <> n.owner_id
            ), array[n.id]
            from roots n
            union all
            select c.id, c.owner_id, t.protected or c.owner_id <> t.owner_id, t.visited || c.id
            from tree t join nodes c on c.parent_id = t.id
            -- 重叠起点已单独入队，不重复展开它的子树
            where not (c.id = any(t.visited)) and c.id not in (select id from roots)
        )
        select id from tree where protected
        """, nativeQuery = true)
    List<UUID> findProtectedNodeIds(@Param("starts") Set<UUID> starts);

    /** 仅判定根本身或其后代是不是边界，不把根之上的边界计入。 */
    @Query(value = """
        with recursive tree(id, parent_id, owner_id, visited) as (
            select id, parent_id, owner_id, array[id] from nodes where id = :rootId
            union all
            select c.id, c.parent_id, c.owner_id, t.visited || c.id
            from tree t join nodes c on c.parent_id = t.id
            where not (c.id = any(t.visited))
        )
        select exists (select 1 from tree t join nodes p on p.id = t.parent_id where p.owner_id <> t.owner_id)
        """, nativeQuery = true)
    boolean containsBoundary(@Param("rootId") UUID rootId);

    interface TrashBatch {
        UUID getId();
        Instant getTrashedAt();
    }

    /** 只扫描最外层批次，内层删除标记必须随整棵树复核，不能单独绕过保护。 */
    @Query(value = """
        with recursive hidden(id) as (
            select c.id from nodes p join nodes c on c.parent_id=p.id where p.trashed_at is not null
            union
            select c.id from nodes c join hidden h on c.parent_id=h.id
        )
        select id, trashed_at as "trashedAt" from nodes n where trashed_at is not null
          and not exists (select 1 from hidden h where h.id=n.id)
        order by trashed_at, id
        """, nativeQuery = true)
    List<TrashBatch> findTrashBatches();

    /** 先确认父链到达真实根、没有环，再向下遍历。不得套用活动树过滤。 */
    String TRASH_TREE = """
        with recursive tree(id, depth) as (
            select id, 0 from nodes where id=:rootId
            union all
            select c.id, t.depth+1 from tree t join nodes c on c.parent_id=t.id
        )
        """;

    @Query(value = TRASH_TREE + """
        select n.id from nodes n join tree t on n.id=t.id order by n.id for update of n
        """, nativeQuery = true)
    List<UUID> lockTrashTree(@Param("rootId") UUID rootId);

    @Query(value = TRASH_TREE + """
        select n.* from nodes n join tree t on n.id=t.id order by t.depth desc, n.id
        """, nativeQuery = true)
    List<Node> trashTreeLeavesFirst(@Param("rootId") UUID rootId);

    @Query(value = TRASH_TREE + "select exists(select 1 from libraries l join tree t on l.root_node_id=t.id)",
        nativeQuery = true)
    boolean containsLibraryRoot(@Param("rootId") UUID rootId);

    /** 回收站列表(本人被删除的节点,最近删除在前)。 */
    List<Node> findByOwnerIdAndTrashedAtIsNotNullOrderByTrashedAtDesc(UUID ownerId);

    boolean existsByParentIdAndNameAndTrashedAtIsNull(UUID parentId, String name);

    /** 重建索引用:按 id 顺序分页遍历全部节点。 */
    List<Node> findTop200ByOrderByIdAsc();

    List<Node> findTop200ByIdGreaterThanOrderByIdAsc(UUID id);
}
