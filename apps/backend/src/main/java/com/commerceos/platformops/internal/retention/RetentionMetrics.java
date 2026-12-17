package com.commerceos.platformops.internal.retention;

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
 * Low-cardinality Micrometer operational metrics for automated Phase 7D.4 retention workers.
 * Never attaches recipient PII, tokens, payloads, or entity identifiers as tags.
 */
@Component
public class RetentionMetrics {

    private final MeterRegistry registry;
    private final AtomicLong lastSuccessEpochSeconds = new AtomicLong(0L);

    public RetentionMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this.registry = registryProvider == null ? null : registryProvider.getIfAvailable();
        if (this.registry != null) {
            Gauge.builder("commerceos.retention.last_success_epoch_seconds", lastSuccessEpochSeconds, AtomicLong::get)
                    .register(this.registry);
        }
    }

    public void recordExecution(String scope, Duration duration) {
        if (registry != null) {
            Counter.builder("commerceos.retention.executions")
                    .tag("scope", scope)
                    .register(registry)
                    .increment();
            if (duration != null && !duration.isNegative()) {
                Timer.builder("commerceos.retention.batch_duration")
                        .tag("scope", scope)
                        .register(registry)
                        .record(duration);
            }
        }
    }

    public void recordSessionsPurged(String pool, int count) {
        incrementBy("commerceos.retention.sessions.purged", "pool", pool, count);
    }

    public void recordTokensPurged(String pool, int count) {
        incrementBy("commerceos.retention.tokens.purged", "pool", pool, count);
    }

    public void recordIdempotencyPurged(String scope, int count) {
        incrementBy("commerceos.retention.idempotency.purged", "scope", scope, count);
    }

    public void recordWebhooksRedacted(String kind, int count) {
        incrementBy("commerceos.retention.webhooks.redacted", "kind", kind, count);
    }

    public void recordNotificationsRedacted(int count) {
        incrementBy("commerceos.retention.notifications.redacted", "kind", "notification_logs", count);
    }

    public void recordOutboxEventsRedacted(int count) {
        incrementBy("commerceos.retention.outbox.redacted", "kind", "outbox_events", count);
    }

    public void recordExportArtifactsCleaned(int count) {
        incrementBy("commerceos.retention.exports.cleaned", "kind", "export_jobs", count);
    }

    public void recordFailure(String scope, String errorClass) {
        if (registry != null) {
            Counter.builder("commerceos.retention.failures")
                    .tag("scope", scope)
                    .tag("error", errorClass == null ? "Unknown" : errorClass)
                    .register(registry)
                    .increment();
        }
    }

    public void recordSuccessTimestamp(Instant now) {
        if (now != null) {
            lastSuccessEpochSeconds.set(now.getEpochSecond());
        }
    }

    private void incrementBy(String name, String tagKey, String tagValue, int count) {
        if (registry != null && count > 0) {
            Counter.builder(name).tag(tagKey, tagValue).register(registry).increment(count);
        }
    }
}
