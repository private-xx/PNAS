package com.pnas.server.notify;

import com.pnas.server.notify.domain.Notification;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
public class WebhookNotificationChannel implements NotificationChannel {

    private static final Logger log = LoggerFactory.getLogger(WebhookNotificationChannel.class);

    private final WebhookSettingsService settings;
    private final WebhookSender sender;
    private final ExecutorService executor = new ThreadPoolExecutor(
        2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128),
        Thread.ofPlatform().daemon().name("pnas-webhook-", 1).factory());

    public WebhookNotificationChannel(WebhookSettingsService settings, WebhookSender sender) {
        this.settings = settings;
        this.sender = sender;
    }

    @Override
    public void dispatch(Notification notification) {
        try {
            var payload = new WebhookSender.Payload("notification", notification.getId(), notification.getLevel(),
                notification.getCategory(), notification.getTitle(), notification.getBody(),
                notification.getCreatedAt().toString());

            if (!TransactionSynchronizationManager.isActualTransactionActive()) {
                submit(payload);
            } else if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        // 配置读取失败时，站内通知已提交。
                        submit(payload);
                    }
                });
            } else {
                log.warn("无法注册事务同步，已丢弃 Webhook 通知 id={}", payload.id());
            }
        } catch (RuntimeException e) {
            log.warn("准备 Webhook 投递失败，已丢弃通知 id={}", notification.getId());
        }
    }

    private void submit(WebhookSender.Payload payload) {
        if (Thread.currentThread().isInterrupted()) {
            log.warn("提交线程已中断，已丢弃 Webhook 通知 id={}", payload.id());
            return;
        }
        try {
            WebhookConfig config = settings.getConfig();
            if (!config.enabled() || config.url().isEmpty() || payload.level().ordinal() < config.minLevel().ordinal()) {
                return;
            }
            executor.execute(() -> deliver(config, payload));
        } catch (RejectedExecutionException e) {
            log.warn("Webhook 投递队列不可用，已丢弃通知 id={}", payload.id());
        } catch (RuntimeException e) {
            log.warn("准备 Webhook 投递失败，已丢弃通知 id={}", payload.id());
        }
    }

    private void deliver(WebhookConfig config, WebhookSender.Payload payload) {
        try {
            WebhookSender.Result result = sender.send(config, payload, true);
            if (!result.ok()) {
                log.warn("Webhook 投递失败 id={} status={}", payload.id(), result.statusCode());
            }
        } catch (RuntimeException e) {
            log.warn("Webhook 投递失败 id={}", payload.id());
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
