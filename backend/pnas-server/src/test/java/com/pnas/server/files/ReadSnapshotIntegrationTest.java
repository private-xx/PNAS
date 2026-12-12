package com.pnas.server.files;

import com.pnas.server.AbstractIntegrationTest;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.blobstore.Sha256;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.iam.AclService;
import com.pnas.server.iam.ShareService;
import com.pnas.server.iam.UserRepository;
import com.pnas.server.iam.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

class ReadSnapshotIntegrationTest extends AbstractIntegrationTest {
    @Autowired FilesService files;
    @Autowired VersionService versions;
    @Autowired UploadService uploads;
    @Autowired UserRepository users;
    @Autowired ShareService shares;
    @Autowired AclService acl;
    @Autowired JdbcTemplate jdbc;
    @SpyBean NodeAccess access;
    SessionPrincipal owner, guest;
    UUID dir;

    private SessionPrincipal member() {
        var user = users.save(User.create("read-" + UUID.randomUUID(), "成员", "unused", User.Role.MEMBER));
        return new SessionPrincipal(user.getId(), user.getUsername(), user.getRole(), UUID.randomUUID());
    }

    @BeforeEach
    void setup() {
        owner = member();
        guest = member();
        dir = files.createDir(owner, null, "共享").id();
        acl.setAcl(owner, dir, List.of(new AclService.EntryDto("USER", guest.userId(), "r", true)));
    }

    private UUID publish(byte value) {
        byte[] bytes = {value};
        UUID id = uploads.start(owner.userId(), dir, "共享文件", 1, null);
        uploads.acceptChunk(owner.userId(), id, 0, new ByteArrayInputStream(bytes), Sha256.hex(bytes));
        return uploads.complete(owner.userId(), id).nodeId();
    }

    @Test
    void revokedReaderCannotSelectNewVersionAfterAuthorization() throws Exception {
        UUID file = publish((byte) 1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            doAnswer(call -> {
                Object allowed = call.callRealMethod();
                worker.submit(() -> {
                    acl.setAcl(owner, dir, List.of());
                    publish((byte) 2);
                }).get(10, TimeUnit.SECONDS);
                return allowed;
            }).when(access).require(guest, file, "READ");
            try (var input = versions.download(guest, file, null, null).stream()) {
                assertThat(input.readAllBytes()).containsExactly(1);
            }
            assertThatThrownBy(() -> versions.download(guest, file, null, null))
                .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void rootsAndChildrenUseRepeatableReadInActualOuterTransaction() {
        var levels = new ArrayList<String>();
        doAnswer(call -> {
            levels.add(jdbc.queryForObject("show transaction_isolation", String.class));
            return call.callRealMethod();
        }).when(access).activeChain(dir);
        doAnswer(call -> {
            levels.add(jdbc.queryForObject("show transaction_isolation", String.class));
            return call.callRealMethod();
        }).when(access).requireActive(dir);
        assertThat(shares.roots(guest)).hasSize(1);
        int roots = levels.size();
        assertThat(roots).isPositive();
        files.list(guest, dir, dir);
        assertThat(levels).hasSizeGreaterThan(roots).containsOnly("repeatable read");
    }
}
