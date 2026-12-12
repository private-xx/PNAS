package com.pnas.server.media;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FileVersionRepository;
import com.pnas.server.files.NodeAccess;
import com.pnas.server.files.domain.FileVersion;
import com.pnas.server.files.domain.Node;
import com.pnas.server.media.domain.MediaAsset;
import com.pnas.server.media.domain.MediaKind;
import com.pnas.server.media.domain.ThumbStatus;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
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
 * 时间线、月桶和日期相册在 SQL 中筛选可读文件的当前版本；单条读取复用文件路径和 ACL 判定。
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
    private final NodeAccess access;
    private final FileVersionRepository versions;

    public MediaTimelineService(MediaAssetRepository assets, NodeAccess access, FileVersionRepository versions) {
        this.assets = assets;
        this.access = access;
        this.versions = versions;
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

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MediaAsset requireReadable(SessionPrincipal me, UUID assetId) {
        return readable(me, assetId).asset();
    }

    record Readable(MediaAsset asset, String name, FileVersion version) {}

    /** 名称、缩略图哈希、详情和 MIME 来自同一授权快照，不在控制器重新按节点选版。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Readable readable(SessionPrincipal me, UUID assetId) {
        MediaAsset asset = assets.findById(assetId).orElseThrow(MediaTimelineService::notFound);
        var chain = access.activeChain(asset.getNodeId());
        if (chain.isEmpty() || chain.getFirst().getKind() != Node.Kind.FILE || !access.hasPermission(me, chain, 'r')) {
            throw notFound();
        }
        var version = versions.findTopByNodeIdOrderByVersionNoDesc(asset.getNodeId())
            .filter(v -> v.getId().equals(asset.getFileVersionId())).orElseThrow(MediaTimelineService::notFound);
        return new Readable(asset, chain.getFirst().getName(), version);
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

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "媒体不存在");
    }
}
