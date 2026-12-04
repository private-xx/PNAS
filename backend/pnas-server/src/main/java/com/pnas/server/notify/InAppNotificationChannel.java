package com.pnas.server.notify;

import com.pnas.server.notify.domain.Notification;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class InAppNotificationChannel implements NotificationChannel {

    private final NotificationRepository notifications;

    public InAppNotificationChannel(NotificationRepository notifications) {
        this.notifications = notifications;
    }

    @Override
    public void dispatch(Notification notification) {
        notifications.save(notification);
    }
}
