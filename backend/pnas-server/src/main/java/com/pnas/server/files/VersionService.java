package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.audit.AuditService;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.MaintenanceLock;
import com.pnas.server.common.MutationLock;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.FilesService.VersionDto;
import com.pnas.server.files.domain.FileVersion;
import com.pnas.server.iam.domain.User;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class VersionService {
    private final MaintenanceLock maintenance;
    private final FilesService files;
    private final NodeAccess access;
    private final FileVersionRepository versions;
    private final MutationLock lock;
    private final VersionWriter writer;
    private final FileEvents events;
    private final AuditService audit;
    private final EntityManager em;

    public VersionService(FilesService files, NodeAccess access, FileVersionRepository versions, MutationLock lock,
                          VersionWriter writer, FileEvents events, AuditService audit, EntityManager em,
                          MaintenanceLock maintenance) {
        this.maintenance = maintenance;
        this.files = files;
        this.access = access;
        this.versions = versions;
        this.lock = lock;
        this.writer = writer;
        this.events = events;
        this.audit = audit;
        this.em = em;
    }

    public record Download(UUID versionId, long totalSize, RangeSpec range, InputStream stream) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Download download(SessionPrincipal me, UUID id, Integer no, String range) {
        FileVersion version;
        if (no == null) {
            version = files.currentVersion(me, id);
        } else {
            access.require(me, id, "HISTORY");
            version = specified(id, no);
        }
        return open(version, range);
    }

    /** 媒体只允许读取索引所指的当前版本，先校验再解析 Range，不暴露新版大小或授权变化。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Download downloadCurrent(SessionPrincipal me, UUID id, UUID expectedVersionId, String range) {
        FileVersion version;
        try {
            version = files.currentVersion(me, id);
        } catch (BusinessException e) {
            if (e.status() == HttpStatus.FORBIDDEN || e.status() == HttpStatus.NOT_FOUND) throw mediaNotFound();
            throw e;
        }
        if (!version.getId().equals(expectedVersionId)) throw mediaNotFound();
        return open(version, range);
    }

    private static BusinessException mediaNotFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "媒体不存在");
    }

    private Download open(FileVersion version, String range) {
        var spec = RangeSpec.parse(range, version.getSizeBytes());
        return new Download(version.getId(), version.getSizeBytes(), spec,
            files.openRange(version.getId(), spec.start(), spec.length()));
    }

    @Transactional
    public VersionDto rollback(SessionPrincipal me, UUID id, int no, int expectedCurrentVersionNo) {
        maintenance.sharedUntilCompletion();
        requirePositive(expectedCurrentVersionNo);
        lock.acquire();
        var file = files.requireNodeForUpdate(id);
        access.require(me, id, "ROLLBACK");
        var source = specified(id, no);
        var current = versions.findTopByNodeIdOrderByVersionNoDesc(id).orElseThrow();
        if (current.getVersionNo() != expectedCurrentVersionNo || current.getVersionNo() == no) {
            throw new BusinessException(ErrorCode.CONFLICT, HttpStatus.CONFLICT, "当前版本已变化或选择了当前版本");
        }
        var appended = writer.append(file, em.getReference(User.class, me.userId()), writer.from(source));
        // created_at 由数据库生成；返回与后续历史列表完全相同的时间。
        em.flush();
        em.refresh(appended);
        audit.record(me.userId(), "VERSION_ROLLBACK", "NODE", id.toString(),
            Map.of("sourceVersionNo", no, "versionNo", appended.getVersionNo()));
        events.afterCommit(Set.of(appended.getId()), Set.of());
        return VersionDto.from(appended);
    }

    private FileVersion specified(UUID id, int no) {
        requirePositive(no);
        return versions.findByNodeIdAndVersionNo(id, no).orElseThrow(() ->
            new BusinessException(ErrorCode.NOT_FOUND, HttpStatus.NOT_FOUND, "文件版本不存在"));
    }

    private void requirePositive(int no) {
        if (no <= 0) throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "版本号必须为正数");
    }
}
