package com.pnas.server.iam;

import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.iam.AclService.EntryDto;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** 节点 ACL 管理接口(FR-AUTH-06):仅 owner 或 ADMIN 可读/写管理。 */
@RestController
@RequestMapping("/api/v1/nodes/{nodeId}/acl")
public class AclController {

    private final AclService acl;

    public AclController(AclService acl) {
        this.acl = acl;
    }

    @GetMapping
    public ResponseEntity<List<EntryDto>> get(@AuthenticationPrincipal SessionPrincipal me,
                                               @PathVariable UUID nodeId) {
        AclService.requireInteractive(me);
        return response(acl.listAcl(me, nodeId));
    }

    @PutMapping
    public ResponseEntity<List<EntryDto>> put(@AuthenticationPrincipal SessionPrincipal me,
                                               @PathVariable UUID nodeId,
                                               @RequestBody List<EntryDto> entries,
                                               @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        AclService.requireInteractive(me);
        return response(acl.setAcl(me, nodeId, entries, ifMatch));
    }

    private ResponseEntity<List<EntryDto>> response(List<EntryDto> entries) {
        return ResponseEntity.ok().eTag(acl.etag(entries)).body(entries);
    }
}
