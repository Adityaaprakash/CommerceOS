package com.commerceos.platformops.internal.exports;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Bounded operational configuration for asynchronous merchant CSV export generation, artifact
 * expiry, and short-lived presigned downloads.
 */
@ConfigurationProperties(prefix = "commerceos.exports")
public record ExportProperties(
        boolean enabled,
        long pollDelayMs,
        Duration leaseDuration,
        int maxAttempts,
        Duration baseRetryDelay,
        Duration maxRetryDelay,
        int maxRows,
        long maxBytes,
        Duration artifactTtl,
        Duration signedUrlTtl,
        int batchSize,
        int maxTenantsPerCycle,
        String cursorHmacKey) {

    public ExportProperties {
        pollDelayMs = pollDelayMs <= 0L ? 5_000L : pollDelayMs;
        leaseDuration = positiveOrDefault(leaseDuration, Duration.ofSeconds(60));
        maxAttempts = boundOrDefault(maxAttempts, 1, 10, 3);
        baseRetryDelay = positiveOrDefault(baseRetryDelay, Duration.ofSeconds(5));
        maxRetryDelay = positiveOrDefault(maxRetryDelay, Duration.ofSeconds(120));
        maxRows = boundOrDefault(maxRows, 1, 500_000, 50_000);
        maxBytes = maxBytes <= 0L || maxBytes > 64L * 1024L * 1024L ? 20L * 1024L * 1024L : maxBytes;
        artifactTtl = positiveOrDefault(artifactTtl, Duration.ofHours(24));
        signedUrlTtl = positiveOrDefault(signedUrlTtl, Duration.ofMinutes(5));
        batchSize = boundOrDefault(batchSize, 1, 100, 10);
        maxTenantsPerCycle = boundOrDefault(maxTenantsPerCycle, 1, 500, 50);
    }

    private static Duration positiveOrDefault(Duration value, Duration fallback) {
        return (value == null || value.isZero() || value.isNegative()) ? fallback : value;
    }

    private static int boundOrDefault(int value, int min, int max, int fallback) {
        return (value < min || value > max) ? fallback : value;
    }
}
