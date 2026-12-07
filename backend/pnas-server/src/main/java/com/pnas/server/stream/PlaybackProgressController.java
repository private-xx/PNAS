package com.pnas.server.stream;

import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.stream.PlaybackProgressService.Progress;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/stream/progress")
public class PlaybackProgressController {

    public record SaveProgressInput(@NotNull Double positionSec, Double durationSec, Boolean completed) {}

    private final PlaybackProgressService service;

    PlaybackProgressController(PlaybackProgressService service) {
        this.service = service;
    }

    @GetMapping("/{nodeId}")
    public Progress get(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID nodeId) {
        return service.get(me, nodeId);
    }

    @PutMapping("/{nodeId}")
    public Progress save(@AuthenticationPrincipal SessionPrincipal me, @PathVariable UUID nodeId,
                         @Valid @RequestBody SaveProgressInput input) {
        return service.save(me, nodeId, input.positionSec(), input.durationSec(), input.completed());
    }
}
