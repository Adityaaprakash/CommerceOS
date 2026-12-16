package com.commerceos.platformops.internal.analytics;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Bounded analytics aggregation and merchant query configuration enforcing explicit worker
 * enablement, bounded batch sizes, definition versioning, and bounded query windows.
 */
@ConfigurationProperties(prefix = "commerceos.analytics")
public record AnalyticsProperties(
        boolean aggregationEnabled,
        long pollDelayMs,
        int maxTenantsPerCycle,
        int bucketBatchSize,
        int defaultDefinitionVersion,
        int maxQueryDays) {

    public AnalyticsProperties {
        pollDelayMs = pollDelayMs <= 0L ? 5_000L : pollDelayMs;
        maxTenantsPerCycle = boundOrDefault(maxTenantsPerCycle, 1, 500, 50);
        bucketBatchSize = boundOrDefault(bucketBatchSize, 1, 500, 100);
        defaultDefinitionVersion = defaultDefinitionVersion < 1 ? 1 : defaultDefinitionVersion;
        maxQueryDays = boundOrDefault(maxQueryDays, 1, 366, 93);
    }

    private static int boundOrDefault(int value, int min, int max, int fallback) {
        return (value < min || value > max) ? fallback : value;
    }
}
