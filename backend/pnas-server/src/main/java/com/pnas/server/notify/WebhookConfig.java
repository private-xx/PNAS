package com.pnas.server.notify;

import com.pnas.server.notify.domain.NotificationLevel;

record WebhookConfig(boolean enabled, String url, String secret, NotificationLevel minLevel) {

    static final WebhookConfig DEFAULT = new WebhookConfig(false, "", "", NotificationLevel.WARN);

    WebhookConfig {
        if (url == null) url = "";
        if (secret == null) secret = "";
        if (minLevel == null) minLevel = NotificationLevel.WARN;
    }

    boolean hasSecret() {
        return !secret.isEmpty();
    }

    @Override
    public String toString() {
        return "WebhookConfig[enabled=" + enabled + ", hasSecret=" + hasSecret() + ", minLevel=" + minLevel + "]";
    }
}
