package com.pnas.server.stream;

import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.stream.LibraryService.ItemView;
import com.pnas.server.stream.LibraryService.LibraryInput;
import com.pnas.server.stream.LibraryService.LibraryView;
import com.pnas.server.stream.LibraryService.UpdateItemInput;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.pnas.server.stream.LibraryService.MAX_POSTER_BYTES;
import static com.pnas.server.stream.LibraryService.requireAdmin;

@RestController
@RequestMapping("/api/v1/libraries")
public class LibraryController {

    private final LibraryService service;

    LibraryController(LibraryService service) {
        this.service = service;
    }

    @GetMapping
    public List<LibraryView> list(@AuthenticationPrincipal SessionPrincipal me) {
        return service.listLibraries(me);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public LibraryView create(@AuthenticationPrincipal SessionPrincipal me, @RequestBody LibraryInput input) {
        requireAdmin(me);
        return service.create(me, input);
    }

    @PatchMapping("/{id}")
    public LibraryView update(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                              @RequestBody LibraryInput input) {
        requireAdmin(me);
        return service.update(me, id, input);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        requireAdmin(me);
        service.delete(me, id);
    }

    @PostMapping("/{id}/scan")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, UUID> scan(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id) {
        requireAdmin(me);
        return Map.of("jobId", service.enqueueScan(me, id));
    }

    @GetMapping("/{id}/items")
    public List<ItemView> listItems(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                                   @RequestParam(required = false) String q) {
        return service.listItems(me, id, q);
    }

    @GetMapping("/{id}/items/{itemId}")
    public ItemView getItem(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                            @PathVariable UUID itemId) {
        return service.getItem(me, id, itemId);
    }

    @PatchMapping("/{id}/items/{itemId}")
    public ItemView updateItem(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                               @PathVariable UUID itemId, @RequestBody UpdateItemInput input) {
        requireAdmin(me);
        return service.updateItem(me, id, itemId, input);
    }

    @PutMapping(path = "/{id}/items/{itemId}/poster", consumes = {
        MediaType.IMAGE_JPEG_VALUE, MediaType.IMAGE_PNG_VALUE, MediaType.APPLICATION_OCTET_STREAM_VALUE
    })
    public ItemView uploadPoster(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                                 @PathVariable UUID itemId, InputStream body) throws IOException {
        requireAdmin(me);
        return service.uploadPoster(me, id, itemId, body.readNBytes(MAX_POSTER_BYTES + 1));
    }

    @GetMapping("/{id}/items/{itemId}/poster")
    public ResponseEntity<byte[]> readPoster(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID id,
                                             @PathVariable UUID itemId) throws IOException {
        var poster = service.readPoster(me, id, itemId);
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG)
            .cacheControl(CacheControl.noCache().cachePrivate()).eTag(poster.sha256()).body(poster.bytes());
    }
}
