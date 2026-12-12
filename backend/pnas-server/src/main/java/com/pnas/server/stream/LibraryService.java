package com.pnas.server.stream;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.DerivedStore;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.job.JobService;
import com.pnas.server.media.MediaTypes;
import com.pnas.server.media.ThumbnailService;
import com.pnas.server.media.domain.MediaKind;
import com.pnas.server.stream.LibraryItemRepository.AssetSummary;
import com.pnas.server.stream.PlaybackProgressService.Progress;
import com.pnas.server.stream.domain.Library;
import com.pnas.server.stream.domain.LibraryItem;
import com.pnas.server.stream.domain.LibraryType;
import lombok.Setter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class LibraryService {

    static final int MAX_POSTER_BYTES = 5 * 1024 * 1024;
    private static final int POSTER_LONG_EDGE = 800;
    private static final int SUMMARY_BATCH_SIZE = 1_000;

    public record LibraryInput(String name, UUID rootNodeId, LibraryType type, Map<String, Object> options) {}

    public record LibraryView(UUID id, String name, UUID rootNodeId, LibraryType type, Map<String, Object> options,
                              long itemCount) {}

    @Setter
    public static class UpdateItemInput {
        // 缺省字段保持 null，JSON null 反序列化为 Optional.empty()，表示清空。
        private Optional<String> title;
        private Optional<Integer> releaseYear;
        private Optional<Integer> seasonNo;
        private Optional<Integer> episodeNo;
        private Optional<String> overview;
    }

    public record ItemView(UUID id, UUID libraryId, UUID nodeId, String title, Integer releaseYear, Integer seasonNo,
                           Integer episodeNo, String overview, String posterSha, Map<String, Object> meta,
                           boolean manualOverride, Long durationMs, boolean hasThumb, String transcodeStatus,
                           Progress progress) {}

    public record Poster(byte[] bytes, String sha256) {}

    private final MaintenanceLock maintenance;
    private final LibraryRepository libraries;
    private final LibraryItemRepository items;
    private final PlaybackProgressRepository progress;
    private final StreamNodeAccess access;
    private final MetadataScraper scraper;
    private final ObjectProvider<JobService> jobs;
    private final AuditService audit;
    private final DerivedStore derived;
    private final ThumbnailService thumbnails;

    LibraryService(LibraryRepository libraries, LibraryItemRepository items, PlaybackProgressRepository progress,
                   StreamNodeAccess access, MetadataScraper scraper, ObjectProvider<JobService> jobs, AuditService audit,
                   DerivedStore derived, ThumbnailService thumbnails, MaintenanceLock maintenance) {
        this.maintenance = maintenance;
        this.libraries = libraries;
        this.items = items;
        this.progress = progress;
        this.access = access;
        this.scraper = scraper;
        this.jobs = jobs;
        this.audit = audit;
        this.derived = derived;
        this.thumbnails = thumbnails;
    }

    @Transactional
    public LibraryView create(SessionPrincipal me, LibraryInput input) {
        requireAdmin(me);
        String name = requiredText(input.name(), "媒体库名称不能为空");
        if (input.rootNodeId() == null || input.type() == null) {
            throw badRequest("媒体库根目录和类型不能为空");
        }
        access.requireActiveDirectory(input.rootNodeId());
        requireUniqueName(name);
        var library = libraries.save(new Library(name, input.rootNodeId(), input.type(),
            input.options() == null ? Map.of() : input.options(), me.userId()));
        auditLibrary(me.userId(), "LIBRARY_CREATE", library.getId(), Map.of("name", name));
        return view(library, 0);
    }

    @Transactional
    public LibraryView update(SessionPrincipal me, UUID libraryId, LibraryInput input) {
        requireAdmin(me);
        Library library = lockLibrary(libraryId);
        UUID rootId = input.rootNodeId() == null ? library.getRootNodeId() : input.rootNodeId();
        access.requireActiveDirectory(rootId);
        String name = input.name() == null ? library.getName() : requiredText(input.name(), "媒体库名称不能为空");
        if (!name.equals(library.getName())) {
            requireUniqueName(name);
        }
        LibraryType type = input.type() == null ? library.getType() : input.type();
        Map<String, Object> options = input.options() == null ? library.getOptions() : input.options();
        library.update(name, rootId, type, options);
        auditLibrary(me.userId(), "LIBRARY_UPDATE", libraryId, Map.of("name", name));
        return view(library, visibleItems(me, library, "").size());
    }

    @Transactional
    public void delete(SessionPrincipal me, UUID libraryId) {
        requireAdmin(me);
        Library library = lockLibrary(libraryId);
        libraries.delete(library);
        auditLibrary(me.userId(), "LIBRARY_DELETE", libraryId, Map.of("name", library.getName()));
    }

    @Transactional
    public UUID enqueueScan(SessionPrincipal me, UUID libraryId) {
        requireAdmin(me);
        // 入队检查独立于执行锁，运行中的扫描应立即返回冲突。
        libraries.lock("library.scan.enqueue:" + libraryId);
        Library library = requireLibrary(libraryId);
        access.requireActiveDirectory(library.getRootNodeId());
        JobService queue = jobs.getObject();
        String key = libraryId.toString();
        if (queue.hasQueuedOrRunning(LibraryScanHandler.TYPE, LibraryScanHandler.LIBRARY_ID, key)) {
            throw conflict("该媒体库已有扫描任务正在排队或运行");
        }
        UUID jobId = queue.enqueue(LibraryScanHandler.TYPE, Map.of(LibraryScanHandler.LIBRARY_ID, key));
        auditLibrary(me.userId(), "LIBRARY_SCAN_TRIGGER", libraryId, Map.of("jobId", jobId.toString()));
        return jobId;
    }

    @Transactional
    public Map<String, Object> scan(UUID libraryId) {
        libraries.lock("library.scan:" + libraryId);
        var library = libraries.findById(libraryId);
        // 管理员可能在已入队的任务开始前删除库。
        if (library.isEmpty()) {
            return Map.of("skipped", true);
        }

        Library target = library.get();
        var existing = items.findAllByLibraryId(libraryId).stream()
            .collect(Collectors.toMap(LibraryItem::getNodeId, item -> item));
        List<LibraryItem> added = new ArrayList<>();
        int scanned = 0;
        UUID rootId = target.getRootNodeId();
        // 库根以上也可能被回收。隐藏资料只从待删除集合移除，不刮削、不计入本次扫描。
        for (var file : items.findFilesToScan(libraryId, rootId, access.isActiveDirectory(rootId))) {
            if (file.getHidden()) {
                existing.remove(file.getId());
                continue;
            }
            MediaKind kind = MediaTypes.classify(file.getName(), file.getMimeType());
            if (kind != MediaKind.VIDEO && (kind != MediaKind.IMAGE || target.getType() != LibraryType.PHOTO)) {
                continue;
            }
            scanned++;
            LibraryItem item = existing.remove(file.getId());
            if (item == null) {
                item = new LibraryItem(libraryId, file.getId());
                added.add(item);
            }
            if (!item.isManualOverride()) {
                var scraped = scraper.scrape(file.getName(), target.getType());
                item.applyScrape(scraped.title(), scraped.releaseYear(), scraped.seasonNo(), scraped.episodeNo());
            }
        }
        items.saveAll(added);
        items.deleteAll(existing.values());
        var result = Map.<String, Object>of("scanned", scanned, "added", added.size(), "removed", existing.size());
        auditLibrary(null, "LIBRARY_SCAN_FINISH", libraryId, result);
        return result;
    }

    @Transactional(readOnly = true)
    public List<LibraryView> listLibraries(SessionPrincipal me) {
        return libraries.findAllByOrderByNameAscIdAsc().stream()
            .filter(library -> access.canReadDirectory(me, library.getRootNodeId()))
            .map(library -> view(library, visibleItems(me, library, "").size()))
            .toList();
    }

    @Transactional(readOnly = true)
    public List<ItemView> listItems(SessionPrincipal me, UUID libraryId, String q) {
        Library library = requireReadableLibrary(me, libraryId);
        var visible = visibleItems(me, library, q == null ? "" : q.strip());
        return itemViews(me, visible);
    }

    @Transactional(readOnly = true)
    public ItemView getItem(SessionPrincipal me, UUID libraryId, UUID itemId) {
        return itemView(me, requireReadableItem(me, requireReadableLibrary(me, libraryId), itemId));
    }

    @Transactional
    public ItemView updateItem(SessionPrincipal me, UUID libraryId, UUID itemId, UpdateItemInput input) {
        requireAdmin(me);
        LibraryItem item = requireReadableItem(me, lockLibrary(libraryId), itemId);
        String title = requiredText(patched(input.title, item.getTitle()), "条目标题不能为空");
        String overview = patched(input.overview, item.getOverview());
        item.edit(title, patched(input.releaseYear, item.getReleaseYear()), patched(input.seasonNo, item.getSeasonNo()),
            patched(input.episodeNo, item.getEpisodeNo()), overview == null ? "" : overview);
        audit.record(me.userId(), "LIBRARY_ITEM_UPDATE", "LIBRARY_ITEM", itemId.toString(),
            Map.of("libraryId", libraryId.toString()));
        return itemView(me, item);
    }

    @Transactional
    public ItemView uploadPoster(SessionPrincipal me, UUID libraryId, UUID itemId, byte[] imageBytes) throws IOException {
        maintenance.sharedUntilCompletion();
        requireAdmin(me);
        LibraryItem item = requireReadableItem(me, lockLibrary(libraryId), itemId);
        if (imageBytes.length == 0 || imageBytes.length > MAX_POSTER_BYTES) {
            throw badRequest("海报须为不超过 5 MiB 的图片");
        }
        byte[] jpeg;
        try (var original = new ByteArrayInputStream(imageBytes)) {
            jpeg = thumbnails.render(original, POSTER_LONG_EDGE, null);
        } catch (IOException e) {
            throw badRequest("海报图片无法解码");
        }
        String sha = Sha256.hex(jpeg);
        if (!derived.posterExists(sha)) {
            derived.writePosterAtomic(sha, jpeg);
        }
        item.setPoster(sha);
        audit.record(me.userId(), "LIBRARY_ITEM_UPDATE", "LIBRARY_ITEM", itemId.toString(),
            Map.of("libraryId", libraryId.toString(), "posterSha", sha));
        return itemView(me, item);
    }

    @Transactional(readOnly = true)
    public Poster readPoster(SessionPrincipal me, UUID libraryId, UUID itemId) throws IOException {
        maintenance.sharedUntilCompletion();
        LibraryItem item = requireReadableItem(me, requireReadableLibrary(me, libraryId), itemId);
        String sha = item.getPosterSha();
        if (sha == null) {
            throw notFound("海报不存在");
        }
        try (var image = derived.openPoster(sha)) {
            return new Poster(image.readAllBytes(), sha);
        } catch (NoSuchFileException e) {
            throw notFound("海报不存在");
        }
    }

    static void requireAdmin(SessionPrincipal me) {
        if (me == null || !me.isAdmin()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "仅管理员可管理媒体库");
        }
    }

    private Library lockLibrary(UUID libraryId) {
        // 与扫描共享事务锁，避免配置或人工编辑在扫描期间被覆盖。
        libraries.lock("library.scan:" + libraryId);
        return requireLibrary(libraryId);
    }

    private Library requireLibrary(UUID libraryId) {
        return libraries.findById(libraryId).orElseThrow(() -> notFound("媒体库不存在"));
    }

    private Library requireReadableLibrary(SessionPrincipal me, UUID libraryId) {
        Library library = requireLibrary(libraryId);
        if (!access.canReadDirectory(me, library.getRootNodeId())) {
            throw notFound("媒体库不存在");
        }
        return library;
    }

    private LibraryItem requireReadableItem(SessionPrincipal me, Library library, UUID itemId) {
        LibraryItem item = items.findByIdAndLibraryId(itemId, library.getId())
            .orElseThrow(() -> notFound("媒体条目不存在"));
        access.requireReadableFile(me, item.getNodeId(), library.getRootNodeId());
        return item;
    }

    private List<LibraryItem> visibleItems(SessionPrincipal me, Library library, String term) {
        return items.findActiveItems(library.getId(), library.getRootNodeId(), term).stream()
            .filter(item -> access.canRead(me, item.getNodeId()))
            .toList();
    }

    private ItemView itemView(SessionPrincipal me, LibraryItem item) {
        return itemViews(me, List.of(item)).getFirst();
    }

    private List<ItemView> itemViews(SessionPrincipal me, List<LibraryItem> visible) {
        var nodeIds = visible.stream().map(LibraryItem::getNodeId).toList();
        var summaries = new HashMap<UUID, AssetSummary>();
        var userProgress = new HashMap<UUID, Progress>();
        for (int start = 0; start < nodeIds.size(); start += SUMMARY_BATCH_SIZE) {
            var batch = nodeIds.subList(start, Math.min(start + SUMMARY_BATCH_SIZE, nodeIds.size()));
            items.findAssetSummaries(batch).forEach(summary -> summaries.put(summary.getNodeId(), summary));
            progress.findByIdUserIdAndIdNodeIdIn(me.userId(), batch)
                .forEach(row -> userProgress.put(row.getId().getNodeId(), Progress.from(row)));
        }
        return visible.stream().map(item -> {
            UUID nodeId = item.getNodeId();
            AssetSummary asset = summaries.get(nodeId);
            return new ItemView(item.getId(), item.getLibraryId(), nodeId, item.getTitle(),
                item.getReleaseYear(), item.getSeasonNo(), item.getEpisodeNo(), item.getOverview(),
                item.getPosterSha(), item.getMeta(), item.isManualOverride(),
                asset == null ? null : asset.getDurationMs(), asset != null && asset.getHasThumb(),
                asset == null ? null : asset.getTranscodeStatus(), userProgress.getOrDefault(nodeId, Progress.DEFAULT));
        }).toList();
    }

    private void requireUniqueName(String name) {
        if (libraries.existsByName(name)) {
            throw conflict("媒体库名称已存在");
        }
    }

    private static LibraryView view(Library library, long count) {
        return new LibraryView(library.getId(), library.getName(), library.getRootNodeId(),
            library.getType(), library.getOptions(), count);
    }

    private void auditLibrary(UUID actor, String action, UUID libraryId, Map<String, Object> details) {
        audit.record(actor, action, "LIBRARY", libraryId.toString(), details);
    }

    private static <T> T patched(Optional<T> value, T oldValue) {
        return value == null ? oldValue : value.orElse(null);
    }

    private static String requiredText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw badRequest(message);
        }
        return value.strip();
    }

    private static BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, message);
    }

    private static BusinessException notFound(String message) {
        return new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, message);
    }

    private static BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, message);
    }
}
