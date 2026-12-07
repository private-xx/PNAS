package com.pnas.server.stream;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/stream")
public class StreamController {

    private static final MediaType M3U8 = MediaType.parseMediaType("application/vnd.apple.mpegurl");
    private static final MediaType MPEG_TS = MediaType.parseMediaType("video/mp2t");

    private final StreamService stream;

    StreamController(StreamService stream) {
        this.stream = stream;
    }

    public record TicketRequest(@NotNull UUID nodeId, boolean forceTranscode) {}

    @PostMapping("/ticket")
    public ResponseEntity<StreamService.TicketView> ticket(@AuthenticationPrincipal SessionPrincipal me,
                                                         @Valid @RequestBody TicketRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(stream.issueTicket(requireSession(me), request.nodeId(), request.forceTranscode()));
    }

    @PostMapping("/{nodeId}/transcode")
    public ResponseEntity<Map<String, UUID>> transcode(@AuthenticationPrincipal SessionPrincipal me,
                                                       @PathVariable UUID nodeId) {
        return ResponseEntity.accepted().body(Map.of("jobId", stream.triggerTranscode(requireSession(me), nodeId)));
    }

    @GetMapping("/{nodeId}/status")
    public StreamService.StatusView status(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID nodeId) {
        return stream.status(requireSession(me), nodeId);
    }

    @GetMapping("/{nodeId}/direct")
    public ResponseEntity<StreamingResponseBody> direct(@PathVariable UUID nodeId,
            @RequestParam(required = false) String ticket, @RequestHeader(value = HttpHeaders.RANGE, required = false) String range) {
        var playback = stream.direct(ticket, nodeId, range);
        var content = playback.content();
        var response = ResponseEntity.status(playback.ranged() ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK)
            .cacheControl(CacheControl.noStore())
            .contentType(playback.contentType())
            .contentLength(content.length())
            .header(HttpHeaders.ACCEPT_RANGES, "bytes")
            .header(HttpHeaders.CONTENT_DISPOSITION, "inline");
        if (playback.ranged()) {
            response.header(HttpHeaders.CONTENT_RANGE,
                "bytes " + content.start() + "-" + (content.start() + content.length() - 1) + "/" + content.totalSize());
        }
        return response.body(body(content.stream()));
    }

    @GetMapping("/{nodeId}/master.m3u8")
    public ResponseEntity<String> master(@PathVariable UUID nodeId, @RequestParam(required = false) String ticket)
            throws IOException {
        return playlist(stream.master(ticket, nodeId));
    }

    @GetMapping("/{nodeId}/{profile}/index.m3u8")
    public ResponseEntity<String> variant(@PathVariable UUID nodeId, @PathVariable String profile,
            @RequestParam(required = false) String ticket) throws IOException {
        return playlist(stream.variant(ticket, nodeId, profile));
    }

    @GetMapping("/{nodeId}/{profile}/{segment:.+\\.ts}")
    public ResponseEntity<StreamingResponseBody> segment(@PathVariable UUID nodeId, @PathVariable String profile,
            @PathVariable String segment, @RequestParam(required = false) String ticket) throws IOException {
        var file = stream.segment(ticket, nodeId, profile, segment);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MPEG_TS)
            .contentLength(file.length()).body(body(file.stream()));
    }

    private static ResponseEntity<String> playlist(String value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(M3U8).body(value);
    }

    private static StreamingResponseBody body(InputStream input) {
        return output -> {
            try (input) {
                input.transferTo(output);
            }
        };
    }

    private static SessionPrincipal requireSession(SessionPrincipal me) {
        if (me == null || me.sessionId() == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, HttpStatus.UNAUTHORIZED, "请先登录");
        }
        return me;
    }
}
