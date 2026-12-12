package com.pnas.server.media;

import com.pnas.server.media.domain.MediaAsset;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 媒体索引读写。时间线与聚合共用可读节点查询，游标为 {@code (taken_at, id)} 倒序元组。
 *
 * <p>原生查询的 {@code kind} 参数用空串表示不过滤，避免 PostgreSQL 对空参数的类型推断问题。</p>
 */
public interface MediaAssetRepository extends JpaRepository<MediaAsset, UUID> {
    Optional<MediaAsset> findByFileVersionId(UUID fileVersionId);

    // 在同一条 SQL 中查组成员关系，无组用户的子查询自然返回空集。
    // tree 中的 anc_* 只含当前节点之前的继承状态，节点自身的 ACL 在 readable 中判定。
    String VISIBLE_ASSETS = """
        WITH RECURSIVE user_acl AS (
            SELECT node_id,
                   bool_or(perms LIKE '%-%') AS self_denied,
                   true AS self_matched,
                   bool_or(perms LIKE '%r%') AS self_allow_r,
                   bool_or(inherited AND perms LIKE '%-%') AS inh_denied,
                   bool_or(inherited) AS inh_matched,
                   bool_or(inherited AND perms LIKE '%r%') AS inh_allow_r
            FROM acl_entries
            WHERE NOT :admin AND (
                (principal_type = 'USER' AND principal_id = :userId)
                OR (principal_type = 'GROUP' AND principal_id IN (
                    SELECT group_id FROM group_members WHERE user_id = :userId
                ))
            )
            GROUP BY node_id
        ),
        tree (id, owner_id, kind, anc_denied, anc_allow_r, visited) AS (
            SELECT n.id, n.owner_id, n.kind, false, false, ARRAY[n.id]
            FROM nodes n
            WHERE n.parent_id IS NULL AND n.trashed_at IS NULL
            UNION ALL
            SELECT c.id, c.owner_id, c.kind,
                   t.anc_denied OR COALESCE(ua.inh_denied, false),
                   CASE WHEN ua.inh_matched THEN ua.inh_allow_r ELSE t.anc_allow_r END,
                   t.visited || c.id
            FROM tree t
            JOIN nodes c ON c.parent_id = t.id AND c.trashed_at IS NULL
            LEFT JOIN user_acl ua ON ua.node_id = t.id
            WHERE t.kind = 'DIR' AND NOT (c.id = ANY(t.visited))
        ),
        readable AS (
            SELECT t.id
            FROM tree t
            LEFT JOIN user_acl ua ON ua.node_id = t.id
            WHERE t.kind = 'FILE' AND CASE
                WHEN :admin OR t.owner_id = :userId THEN true
                WHEN t.anc_denied OR COALESCE(ua.self_denied, false) THEN false
                WHEN ua.self_matched THEN ua.self_allow_r
                ELSE t.anc_allow_r
            END
        ),
        visible_assets AS (
            SELECT ma.*
            FROM readable r
            JOIN media_assets ma ON ma.node_id = r.id
            WHERE ma.file_version_id = (
                SELECT v.id FROM file_versions v WHERE v.node_id = r.id
                ORDER BY v.version_no DESC LIMIT 1
            )
        )
        """;

    String TIMELINE_ITEMS = """
        SELECT ma.id, ma.node_id, n.name, ma.kind, ma.taken_at, ma.width, ma.height,
               ma.duration_ms, ma.thumb_status, v.size_bytes
        FROM visible_assets ma
        JOIN nodes n ON n.id = ma.node_id
        JOIN file_versions v ON v.id = ma.file_version_id
        WHERE (CAST(:kind AS text) = '' OR ma.kind = CAST(:kind AS text))
        """;

    String TIMELINE_ORDER_AND_LIMIT = """
        ORDER BY ma.taken_at DESC, ma.id DESC
        LIMIT :limit
        """;

    /** 时间线第一页:按 (taken_at, id) 倒序取一页。 */
    @Query(value = VISIBLE_ASSETS + TIMELINE_ITEMS + TIMELINE_ORDER_AND_LIMIT, nativeQuery = true)
    List<Object[]> timelinePageFirst(@Param("userId") UUID userId,
                                     @Param("admin") boolean admin,
                                     @Param("kind") String kind,
                                     @Param("limit") int limit);

    /** 时间线后续页:游标元组 {@code (taken_at, id)} 严格小于上一页最后一条。 */
    @Query(value = VISIBLE_ASSETS + TIMELINE_ITEMS + """
          AND (ma.taken_at, ma.id) < (CAST(:cursorTakenAt AS timestamptz), CAST(:cursorId AS uuid))
        """ + TIMELINE_ORDER_AND_LIMIT, nativeQuery = true)
    List<Object[]> timelinePageAfter(@Param("userId") UUID userId,
                                     @Param("admin") boolean admin,
                                     @Param("kind") String kind,
                                     @Param("cursorTakenAt") String cursorTakenAt,
                                     @Param("cursorId") String cursorId,
                                     @Param("limit") int limit);

    String MONTH_COUNTS = """
        SELECT to_char(ma.taken_at, 'YYYY-MM') AS period, count(*) AS cnt
        FROM visible_assets ma
        WHERE (CAST(:kind AS text) = '' OR ma.kind = CAST(:kind AS text))
        """;

    String MONTH_ORDER = """
        GROUP BY period
        ORDER BY period DESC
        """;

    /**
     * 某一年的月份桶计数(受读权限与回收站约束)。
     *
     * <p><b>时区语义(R13/R16):</b>{@code to_char}/{@code date_part} 使用 PostgreSQL 会话
     * TimeZone。PgJDBC 默认把会话 TimeZone 设为 JVM 默认时区,因此月桶与 {@code ExifReader}
     * 的"EXIF 无时区按本地墙上时间解释"一致;若部署显式配置了不同的 server/JDBC TimeZone,
     * 跨月/跨日边界的分组会整体偏移。</p>
     */
    @Query(value = VISIBLE_ASSETS + MONTH_COUNTS + """
          AND date_part('year', ma.taken_at) = :year
        """ + MONTH_ORDER, nativeQuery = true)
    List<Object[]> bucketCountsForYear(@Param("userId") UUID userId,
                                       @Param("admin") boolean admin,
                                       @Param("year") int year,
                                       @Param("kind") String kind);

    /** 全部年份的月份桶计数(日期相册视图);时区语义同 {@link #bucketCountsForYear}。 */
    @Query(value = VISIBLE_ASSETS + MONTH_COUNTS + MONTH_ORDER, nativeQuery = true)
    List<Object[]> bucketCountsAll(@Param("userId") UUID userId,
                                   @Param("admin") boolean admin,
                                   @Param("kind") String kind);
}
