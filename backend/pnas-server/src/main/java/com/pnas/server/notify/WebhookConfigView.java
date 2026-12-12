package com.pnas.server.notify;

import com.pnas.server.notify.domain.NotificationLevel;

public record WebhookConfigView(boolean enabled, String url, boolean hasSecret,
                                NotificationLevel minLevel, boolean allowPrivateAddresses) {}
