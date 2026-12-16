package com.commerceos.platformops.internal.retention;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Bounded operational retention worker configuration enforcing documented 30-day session/webhook/
 * notification/outbox redaction and 7-day idempotency defaults.
 */
@ConfigurationProperties(prefix = "commerceos.retention")
public record RetentionProperties(
        boolean enabled,
        long pollDelayMs,
        Duration sessionRetention,
        Duration idempotencyRetention,
        Duration webhookRedactionRetention,
        Duration notificationPiiRetention,
        Duration outboxPiiRetention,
        int batchSize,
        int maxTenantsPerCycle) {

    public RetentionProperties {
        pollDelayMs = pollDelayMs <= 0L ? 3_600_000L : pollDelayMs;
        sessionRetention = positiveOrDefault(sessionRetention, Duration.ofDays(30));
        idempotencyRetention = positiveOrDefault(idempotencyRetention, Duration.ofDays(7));
        webhookRedactionRetention = positiveOrDefault(webhookRedactionRetention, Duration.ofDays(30));
        notificationPiiRetention = positiveOrDefault(notificationPiiRetention, Duration.ofDays(30));
        outboxPiiRetention = positiveOrDefault(outboxPiiRetention, Duration.ofDays(30));
        batchSize = boundOrDefault(batchSize, 1, 500, 100);
        maxTenantsPerCycle = boundOrDefault(maxTenantsPerCycle, 1, 500, 50);
    }

    private static Duration positiveOrDefault(Duration value, Duration fallback) {
        return (value == null || value.isZero() || value.isNegative()) ? fallback : value;
    }

    private static int boundOrDefault(int value, int min, int max, int fallback) {
        return (value < min || value > max) ? fallback : value;
    }
}
