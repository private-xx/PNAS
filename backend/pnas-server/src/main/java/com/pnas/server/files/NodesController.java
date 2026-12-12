package com.pnas.server.files;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.iam.ShareService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.InputStream;
import java.util.List;
import java.util.UUID;

/** 目录/文件 REST 接口(架构 §7;FR-FS-01/02/03/04)。所有判定在服务端完成。 */
@RestController
@RequestMapping("/api/v1/nodes")
public class NodesController {

    private final FilesService files;
    private final ShareService shares;
    private final TreeTransferService transfers;

    public NodesController(FilesService files, ShareService shares, TreeTransferService transfers) {
        this.transfers = transfers;
        this.shares = shares;
        this.files = files;
    }

    public record CreateDir(UUID parentId, String name) {}
    public record Transfer(UUID destParentId, String name) {}
    public record Rename(String name) {}
    public record Home(UUID id) {}

    @GetMapping("/home")
    public Home home(@AuthenticationPrincipal SessionPrincipal me) {
        return new Home(files.homeOf(me).getId());
    }

    @GetMapping("/shared-with-me")
    public List<FilesService.NodeDto> shared(@AuthenticationPrincipal SessionPrincipal me) {
        return shares.roots(me);
    }

    @GetMapping("/{id}/share-targets")
    public List<ShareService.Target> targets(@AuthenticationPrincipal SessionPrincipal me,
                                              @PathVariable UUID id, @RequestParam(defaultValue = "") String q) {
        return shares.targets(me, id, q);
    }

    @GetMapping
    public List<FilesService.NodeDto> list(@AuthenticationPrincipal SessionPrincipal me,
                                           @RequestParam(required = false) UUID parentId,
                                           @RequestParam(required = false) UUID shareRootId,
                                           @RequestParam(name = "trash", defaultValue = "false") boolean trash) {
        if (trash && shareRootId != null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "回收站不能指定共享入口");
        }
        return trash ? files.listTrash(me) : files.list(me, parentId, shareRootId);
    }

    @PostMapping
    public FilesService.NodeDto createDir(@AuthenticationPrincipal SessionPrincipal me,
                                          @RequestBody CreateDir req) {
        return files.createDir(me, req.parentId(), req.name());
    }

    @PatchMapping("/{id}")
    public FilesService.NodeDto rename(@AuthenticationPrincipal SessionPrincipal me,
                                       @PathVariable UUID id, @RequestBody Rename req) {
        return files.rename(me, id, req.name());
    }

    @PostMapping("/{id}/move")
    public FilesService.NodeDto move(@AuthenticationPrincipal SessionPrincipal me,
                                     @PathVariable UUID id, @RequestBody Transfer req) {
        return transfers.move(me, id, req.destParentId(), req.name());
    }

    @PostMapping("/{id}/copy")
    public FilesService.NodeDto copy(@AuthenticationPrincipal SessionPrincipal me,
                                     @PathVariable UUID id, @RequestBody Transfer req) {
        return transfers.copy(me, id, req.destParentId(), req.name());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void trash(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        files.trash(me, id);
    }

    @PostMapping("/{id}/restore")
    public FilesService.NodeDto restore(@AuthenticationPrincipal SessionPrincipal me,
                                        @PathVariable UUID id) {
        return files.restore(me, id);
    }

    @GetMapping("/{id}/versions")
    public List<FilesService.VersionDto> versions(@AuthenticationPrincipal SessionPrincipal me,
                                                  @PathVariable UUID id) {
        return files.listVersions(me, id);
    }

    /** 下载(支持单段 Range:bytes=start-end / bytes=start-)。 */
    @GetMapping("/{id}/content")
    public ResponseEntity<StreamingResponseBody> content(
            @AuthenticationPrincipal SessionPrincipal me,
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range) {

        long total = files.sizeOf(me, id);
        RangeSpec spec = RangeSpec.parse(range, total);
        var cs = files.content(me, id, spec.start(), spec.length());
        var builder = ResponseEntity.status(spec.ranged() ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK)
            .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(cs.length()))
            .header(HttpHeaders.ACCEPT_RANGES, "bytes")
            .contentType(MediaType.APPLICATION_OCTET_STREAM);
        if (spec.ranged()) {
            builder.header(HttpHeaders.CONTENT_RANGE,
                "bytes " + spec.start() + "-" + (spec.start() + cs.length() - 1) + "/" + total);
        }
        StreamingResponseBody body = out -> {
            try (InputStream in = cs.stream()) {
                in.transferTo(out);
            }
        };
        return builder.body(body);
    }
}
