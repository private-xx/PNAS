package com.pnas.server.notify;

import com.pnas.server.auth.SessionPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    private final NotificationService notifications;

    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    @GetMapping
    public NotificationService.Page list(@AuthenticationPrincipal SessionPrincipal me,
                                         @RequestParam(defaultValue = "false") boolean unreadOnly,
                                         @RequestParam(required = false) String cursor,
                                         @RequestParam(defaultValue = "50") int limit) {
        return notifications.list(me.userId(), unreadOnly, cursor, limit);
    }

    @GetMapping("/unread-count")
    public Map<String, Long> unreadCount(@AuthenticationPrincipal SessionPrincipal me) {
        return Map.of("unreadCount", notifications.unreadCount(me.userId()));
    }

    @PostMapping("/{id}/read")
    public NotificationService.NotificationDto markRead(@AuthenticationPrincipal SessionPrincipal me,
                                                        @PathVariable UUID id) {
        return notifications.markRead(me.userId(), id);
    }

    @PostMapping("/read-all")
    public Map<String, Integer> markAllRead(@AuthenticationPrincipal SessionPrincipal me) {
        return Map.of("updated", notifications.markAllRead(me.userId()));
    }
}
