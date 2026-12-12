package com.pnas.server.files;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MovedUploadReceiptIntegrationTest extends TrashTestBase {
    @Autowired UploadService uploads;
    @Autowired TreeTransferService transfers;

    @Test
    void purgingOldDirectoryPreservesOnlyReceiptsForSurvivingVersions() throws Exception {
        UUID root = dir(home), before = dir(root), after = dir(home);
        UUID moved = uploads.start(owner.user(), before, "文档", 0);
        var original = uploads.complete(owner.id(), moved);
        transfers.move(owner.me(), original.nodeId(), after, "改名");
        UUID replacement = uploads.start(owner.user(), before, "文档", 0);
        var other = uploads.complete(owner.id(), replacement);
        assertThat(other.nodeId()).isNotEqualTo(original.nodeId());

        trash(root, DUE);
        as(owner, delete(PERMANENT, root).param("trashedAt", DUE.toString())).andExpect(status().isNoContent());
        assertThat(nodes.existsById(other.nodeId())).isFalse();
        assertThat(jdbc.queryForList("select id from upload_sessions where id in (?,?)", UUID.class, moved, replacement))
            .containsExactly(moved);
        assertThat(uploads.complete(owner.id(), moved)).isEqualTo(original);
        assertThat(jdbc.queryForObject("select count(*) from file_versions where node_id=?", Integer.class,
            original.nodeId())).isOne();

        trash(after, DUE);
        as(owner, delete(PERMANENT, after).param("trashedAt", DUE.toString())).andExpect(status().isNoContent());
        assertThat(jdbc.queryForList("select id from upload_sessions where id=?", UUID.class, moved)).isEmpty();
    }
}
