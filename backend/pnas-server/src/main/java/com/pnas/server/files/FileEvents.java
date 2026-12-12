package com.pnas.server.files;

import com.pnas.server.job.JobService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
public class FileEvents {
    private static final Logger log = LoggerFactory.getLogger(FileEvents.class);
    private final FileVersionRepository versions;
    private final ObjectProvider<JobService> jobs;
    private final TransactionTemplate enqueueTx;

    public FileEvents(FileVersionRepository versions, ObjectProvider<JobService> jobs, PlatformTransactionManager manager) {
        this.versions = versions;
        this.jobs = jobs;
        // afterCommit 仍绑定原事务资源，默认传播会加入已提交事务，导致队列丢写。
        this.enqueueTx = new TransactionTemplate(manager);
        this.enqueueTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void afterCommit(Set<UUID> versionIds, Set<UUID> libraryIds) {
        var media = Set.copyOf(versionIds);
        var libraries = Set.copyOf(libraryIds);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                media.forEach(id -> enqueue("media.scan", id, () -> scanVersion(id)));
                libraries.forEach(id -> enqueue("library.scan", id, () ->
                    jobs.getObject().enqueue("library.scan", Map.of("libraryId", id.toString()))));
            }
        });
    }

    private void scanVersion(UUID versionId) {
        versions.findById(versionId).ifPresent(version -> jobs.getObject().enqueue("media.scan", Map.of(
            "nodeId", version.getNode().getId().toString(), "versionId", versionId.toString()), 10, 0));
    }

    /** 每项独立提交；单项失败不影响后续入队，已提交的文件操作可通过重建索引补扫。 */
    private void enqueue(String type, UUID id, Runnable action) {
        try {
            enqueueTx.executeWithoutResult(status -> action.run());
        } catch (RuntimeException e) {
            log.warn("提交后入队失败，类型={} 标识={}", type, id, e);
        }
    }
}
