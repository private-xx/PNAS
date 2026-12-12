package com.pnas.server.files;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.files.domain.Node;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.GroupService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpStatus.*;

class SharedWriteIntegrationTest extends AbstractIntegrationTest {
    @Autowired FilesService files;
    @Autowired UploadService uploads;
    @Autowired UploadSessionRepository sessions;
    @Autowired FileVersionRepository versions;
    @Autowired NodeRepository nodes;
    @Autowired UserRepository users;
    @Autowired GroupService groups;
    @Autowired AclService acl;
    @Autowired JdbcTemplate jdbc;
    private User bob;
    private SessionPrincipal owner, writer;
    private UUID aliceId, bobId, groupId, shared;

    @BeforeEach
    void setup() {
        User alice = users.save(User.create("a-" + UUID.randomUUID(), "甲", "unused", User.Role.MEMBER));
        bob = users.save(User.create("b-" + UUID.randomUUID(), "乙", "unused", User.Role.MEMBER));
        aliceId = alice.getId();
        bobId = bob.getId();
        owner = new SessionPrincipal(aliceId, alice.getUsername(), alice.getRole(), UUID.randomUUID());
        writer = new SessionPrincipal(bobId, bob.getUsername(), bob.getRole(), UUID.randomUUID());
        groupId = groups.create("共享-" + UUID.randomUUID()).id();
        groups.addMember(groupId, bobId);
        shared = files.createDir(owner, null, "共享").id();
        acl.setAcl(owner, shared, List.of(new AclService.EntryDto("GROUP", groupId, "rwd", true)));
    }

    private void rejected(HttpStatus status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(BusinessException.class,
            ex -> assertThat(ex.status()).isEqualTo(status));
    }

    private void send(UUID session) {
        byte[] bytes = {42};
        uploads.acceptChunk(bobId, session, 0, new ByteArrayInputStream(bytes), Sha256.hex(bytes));
    }

    @Test
    void sharedWritesBelongToDestination() {
        var dir = files.createDir(writer, shared, "目录");
        UUID upload = uploads.start(bob, dir.id(), "文件", 1);
        send(upload);
        UUID file = uploads.complete(bobId, upload).nodeId();
        Node node = nodes.findById(file).orElseThrow();
        var version = versions.findTopByNodeIdOrderByVersionNoDesc(file).orElseThrow();
        assertThat(node.getOwner().getId()).isEqualTo(aliceId);
        assertThat(nodes.findById(dir.id()).orElseThrow().getOwner().getId()).isEqualTo(aliceId);
        assertThat(version.getCreatedBy().getId()).isEqualTo(bobId);
        assertThat(dir.capabilities()).contains("RENAME").doesNotContain("SHARE");
        files.rename(writer, file, "改名");
        assertThat(jdbc.queryForList("select actor_id from audit_events where resource_id in (?, ?)",
            UUID.class, dir.id().toString(), file.toString())).containsExactly(bobId, bobId, bobId);
        UUID pending = uploads.start(bob, dir.id(), "待提交", 1);
        send(pending);
        groups.removeMember(groupId, bobId);
        rejected(FORBIDDEN, () -> send(pending));
        rejected(FORBIDDEN, () -> uploads.complete(bobId, pending));
        rejected(FORBIDDEN, () -> uploads.complete(bobId, upload));
        rejected(FORBIDDEN, () -> files.content(writer, file, 0, 1));
        assertThat(files.sizeOf(owner, file)).isOne();
    }

    @Test
    void revocationDuringTransferDoesNotWaitForBodyOrRegisterChunk() throws Exception {
        byte[] bytes = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
        UUID session = uploads.start(bob, shared, "传输中", bytes.length);
        var reading = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var body = new ByteArrayInputStream(bytes) {
            @Override public int read(byte[] buf, int off, int len) {
                reading.countDown();
                try {
                    assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException ex) {
                    throw new AssertionError(ex);
                }
                return super.read(buf, off, len);
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var transfer = pool.submit(() -> rejected(FORBIDDEN,
                () -> uploads.acceptChunk(bobId, session, 0, body, Sha256.hex(bytes))));
            try {
                assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
                pool.submit(() -> groups.removeMember(groupId, bobId)).get(5, TimeUnit.SECONDS);
            } finally {
                resume.countDown();
            }
            transfer.get(5, TimeUnit.SECONDS);
        }
        assertThat(sessions.findById(session).orElseThrow().getChunkHashes()).isEmpty();
    }

    @Test
    void overwriteAndRenameNeedFileAndParentWrite() {
        UUID file = uploads.complete(bobId, uploads.start(bob, shared, "已有", 0)).nodeId();
        UUID pending = uploads.start(bob, shared, "已有", 1);
        send(pending);
        acl.setAcl(owner, file, List.of(new AclService.EntryDto("USER", bobId, "r", true)));
        assertThat(files.list(writer, shared, shared).getFirst().capabilities()).doesNotContain("RENAME");
        rejected(FORBIDDEN, () -> files.rename(writer, file, "改名"));
        rejected(FORBIDDEN, () -> uploads.start(bob, shared, "已有", 0));
        rejected(FORBIDDEN, () -> send(pending));
        rejected(FORBIDDEN, () -> uploads.complete(bobId, pending));
        acl.setAcl(owner, file, List.of(new AclService.EntryDto("USER", bobId, "rw", true)));
        acl.setAcl(owner, shared, List.of(new AclService.EntryDto("GROUP", groupId, "r", true)));
        rejected(FORBIDDEN, () -> files.rename(writer, file, "改名"));
        rejected(FORBIDDEN, () -> uploads.complete(bobId, pending));
    }

    @Test
    void namesRootsAndLegacyOwner() {
        UUID dir = files.createDir(owner, shared, "子目录").id();
        for (String name : new String[]{null, " ", ".", "..", "a/b", "a\\b", "a\nb", "a\u007fb"}) {
            rejected(BAD_REQUEST, () -> files.createDir(writer, shared, name));
            rejected(BAD_REQUEST, () -> files.rename(writer, dir, name));
            rejected(BAD_REQUEST, () -> uploads.start(bob, shared, name, 0));
        }
        UUID home = files.homeOf(owner).getId();
        rejected(FORBIDDEN, () -> files.rename(owner, home, "改名"));
        acl.setAcl(owner, home, List.of(new AclService.EntryDto("USER", bobId, "rw", true)));
        rejected(FORBIDDEN, () -> files.rename(writer, shared, "改名"));
        var legacy = nodes.save(Node.file(bob, nodes.findById(shared).orElseThrow(), "旧属主"));
        var admin = users.findByUsername("admin").orElseThrow();
        var done = uploads.complete(admin.getId(), uploads.start(admin, shared, "旧属主", 0));
        assertThat(done.nodeId()).isEqualTo(legacy.getId());
        assertThat(nodes.findById(done.nodeId()).orElseThrow().getOwner().getId()).isEqualTo(bobId);
        UUID clash = uploads.start(bob, shared, "冲突", 0);
        files.createDir(owner, shared, "冲突");
        rejected(CONFLICT, () -> uploads.complete(bobId, clash));
    }
}
