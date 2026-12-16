package com.commerceos.platformops.internal.analytics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Low-cardinality Micrometer operational metrics for analytics ingestion and rollup aggregation.
 * Never attaches customer PII, order IDs, or tenant IDs as metric tags.
 */
@Component
public class AnalyticsMetrics {

    private final MeterRegistry registry;
    private final AtomicLong lastAggregationSuccessEpochSeconds = new AtomicLong(0L);

    public AnalyticsMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this.registry = registryProvider == null ? null : registryProvider.getIfAvailable();
        if (this.registry != null) {
            Gauge.builder(
                            "commerceos.analytics.last_success_epoch_seconds",
                            lastAggregationSuccessEpochSeconds,
                            AtomicLong::get)
                    .register(this.registry);
        }
    }

    public void recordEventIngested(CommerceEventType eventType, boolean eligibleForMetrics) {
        if (registry != null && eventType != null) {
            Counter.builder("commerceos.analytics.events.ingested")
                    .tag("event_type", eventType.name())
                    .tag("eligible", Boolean.toString(eligibleForMetrics))
                    .register(registry)
                    .increment();
        }
    }

    public void recordBucketsAggregated(AnalyticsTimezone timezone, int count) {
        if (registry != null && timezone != null && count > 0) {
            Counter.builder("commerceos.analytics.buckets.aggregated")
                    .tag("timezone", timezone.zoneName())
                    .register(registry)
                    .increment(count);
        }
    }

    public void recordCycleExecution(String scope, Duration duration) {
        if (registry != null) {
            Counter.builder("commerceos.analytics.aggregation.executions")
                    .tag("scope", scope == null ? "unknown" : scope)
                    .register(registry)
                    .increment();
            if (duration != null && !duration.isNegative()) {
                Timer.builder("commerceos.analytics.aggregation.duration")
                        .tag("scope", scope == null ? "unknown" : scope)
                        .register(registry)
                        .record(duration);
            }
        }
    }

    public void recordFailure(String scope, String errorClass) {
        if (registry != null) {
            Counter.builder("commerceos.analytics.aggregation.failures")
                    .tag("scope", scope == null ? "unknown" : scope)
                    .tag("error", errorClass == null ? "Unknown" : errorClass)
                    .register(registry)
                    .increment();
        }
    }

    public void recordSuccessTimestamp(Instant now) {
        if (now != null) {
            lastAggregationSuccessEpochSeconds.set(now.getEpochSecond());
        }
    }
}
