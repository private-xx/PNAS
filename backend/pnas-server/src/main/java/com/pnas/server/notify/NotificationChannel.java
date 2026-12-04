package com.pnas.server.notify;

import com.pnas.server.notify.domain.Notification;

public interface NotificationChannel {
    void dispatch(Notification notification);
}
