package com.pnas.server.media;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.NodeRepository;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclService;
import com.pnas.server.media.domain.MediaAsset;
import com.pnas.server.media.domain.MediaKind;
import com.pnas.server.media.domain.ThumbStatus;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 时间线、月桶和日期相册在 SQL 中应用与 {@link AclService#hasPermission} 一致的读权限，
 * 并跳过回收站子树。单条读取直接调用 ACL 判定并检查回收状态。
 */
@Service
public class MediaTimelineService {

    public record TimelineItem(UUID assetId, UUID nodeId, String name, MediaKind kind, Instant takenAt,
                               Integer width, Integer height, Long durationMs, ThumbStatus thumbStatus,
                               long sizeBytes) {}

    public record PeriodCount(String period, long count) {}

    public record YearMonths(int year, List<PeriodCount> months) {}

    private static final int MAX_LIMIT = 200;
    /** 原生查询以空串表示"不过滤 kind",避免可空参数在 PostgreSQL 下的类型推断问题(R6)。 */
    private static final String ANY_KIND = "";

    private final MediaAssetRepository assets;
    private final NodeRepository nodes;
    private final AclService acl;

    public MediaTimelineService(MediaAssetRepository assets, NodeRepository nodes, AclService acl) {
        this.assets = assets;
        this.nodes = nodes;
        this.acl = acl;
    }

    /** 游标分页:返回按 taken_at 倒序的一页;cursor 为空表示第一页。 */
    @Transactional(readOnly = true)
    public List<TimelineItem> timeline(SessionPrincipal me, String cursor, int limit, MediaKind kindFilter) {
        int cap = Math.min(Math.max(limit, 1), MAX_LIMIT);
        Cursor parsed = parseCursor(cursor);
        String kind = kindParam(kindFilter);
        List<Object[]> rows = parsed == null
            ? assets.timelinePageFirst(me.userId(), me.isAdmin(), kind, cap)
            : assets.timelinePageAfter(me.userId(), me.isAdmin(), kind, parsed.takenAt().toString(),
                parsed.assetId().toString(), cap);
        List<TimelineItem> items = new ArrayList<>(rows.size());
        for (Object[] r : rows) {
            items.add(new TimelineItem((UUID) r[0], (UUID) r[1], (String) r[2],
                MediaKind.valueOf((String) r[3]), toInstant(r[4]),
                (Integer) r[5], (Integer) r[6],
                r[7] == null ? null : ((Number) r[7]).longValue(),
                ThumbStatus.valueOf((String) r[8]), ((Number) r[9]).longValue()));
        }
        return items;
    }

    /** 某一年的月份桶;只统计我可读且未进回收站的媒体。 */
    @Transactional(readOnly = true)
    public List<PeriodCount> buckets(SessionPrincipal me, int year, MediaKind kindFilter) {
        return toPeriodCounts(assets.bucketCountsForYear(me.userId(), me.isAdmin(), year, kindParam(kindFilter)));
    }

    /** 日期相册视图:年 → 月桶(按月倒序、年倒序)。 */
    @Transactional(readOnly = true)
    public List<YearMonths> albumsDates(SessionPrincipal me) {
        Map<Integer, List<PeriodCount>> byYear = new LinkedHashMap<>();
        for (PeriodCount c : toPeriodCounts(assets.bucketCountsAll(me.userId(), me.isAdmin(), ANY_KIND))) {
            int year = Integer.parseInt(c.period().substring(0, 4));
            byYear.computeIfAbsent(year, y -> new ArrayList<>()).add(c);
        }
        List<YearMonths> out = new ArrayList<>(byYear.size());
        byYear.forEach((year, months) -> out.add(new YearMonths(year, List.copyOf(months))));
        return out;
    }

    /** 单条读取:不存在、已回收、无读权限一律 404(不泄露存在性)。 */
    @Transactional(readOnly = true)
    public MediaAsset requireReadable(SessionPrincipal me, UUID assetId) {
        MediaAsset asset = assets.findById(assetId).orElseThrow(MediaTimelineService::notFound);
        Node node = nodes.findById(asset.getNodeId()).orElseThrow(MediaTimelineService::notFound);
        // 关键:不能只查节点自身的 trashed_at。M2 删除目录是逐节点的,子节点仍为 null,
        // 若不沿父链判断,回收站目录下的媒体仍会经 /thumb、/content 被读出来。
        if (inTrashedSubtree(node) || !acl.hasPermission(me, node.getId(), 'r')) {
            throw notFound();
        }
        return asset;
    }

    // ---------------------------------------------------------------- 内部

    private record Cursor(Instant takenAt, UUID assetId) {}

    private static Cursor parseCursor(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] parts = raw.split("\\|", 2);
        if (parts.length != 2) {
            throw badCursor();
        }
        try {
            return new Cursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        } catch (RuntimeException e) {
            throw badCursor();
        }
    }

    private static BusinessException badCursor() {
        return new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST,
            "cursor 格式不合法,应为 <ISO-8601 时间>|<assetId>");
    }

    private static String kindParam(MediaKind kind) {
        return kind == null ? ANY_KIND : kind.name();
    }

    private static List<PeriodCount> toPeriodCounts(List<Object[]> rows) {
        List<PeriodCount> out = new ArrayList<>(rows.size());
        for (Object[] r : rows) {
            out.add(new PeriodCount((String) r[0], ((Number) r[1]).longValue()));
        }
        return out;
    }

    /** timestamptz 的 JDBC 表示可能是 Timestamp 或 OffsetDateTime,两者都归一为 Instant。 */
    private static Instant toInstant(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        throw new IllegalStateException("无法解析 taken_at: " + value);
    }

    /** 节点自身或任一祖先在回收站中(M2 回收站逐节点,删除目录不会级联标记子节点)。 */
    private static boolean inTrashedSubtree(Node node) {
        for (Node current = node; current != null; current = current.getParent()) {
            if (current.getTrashedAt() != null) {
                return true;
            }
        }
        return false;
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "媒体不存在");
    }
}
