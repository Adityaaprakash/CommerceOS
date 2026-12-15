package com.commerceos.platformops.internal.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Centralized platform-owned notification sender, recipient hashing, and delivery retry configuration.
 * Provider credentials and HMAC keys must never be logged or exposed via HTTP APIs.
 */
@ConfigurationProperties(prefix = "commerceos.notifications")
public record NotificationProperties(
        String recipientHmacKey, SenderProperties sender, WorkerDeliveryProperties worker) {

    public NotificationProperties {
        if (sender == null) {
            sender = new SenderProperties("noreply@commerceos.example", "CommerceOS", false);
        }
        if (worker == null) {
            worker = new WorkerDeliveryProperties(true, 5L, 300L, 5, 30L);
        }
    }

    public record SenderProperties(String fromAddress, String fromName, boolean verified) {}

    public record WorkerDeliveryProperties(
            boolean enabled, long baseRetrySeconds, long maxRetrySeconds, int maxAttempts, long leaseSeconds) {}
}
