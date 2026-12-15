package com.commerceos.platformops.internal.notification;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Low-cardinality Micrometer operational signals for transactional notifications.
 * Strictly avoids high-cardinality or PII tags (never emits emails, orderIds, or raw payloads).
 */
@Component
public class NotificationMetrics {

    private final MeterRegistry registry;

    public NotificationMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this.registry = registryProvider == null ? null : registryProvider.getIfAvailable();
    }

    public void recordAttempt(String templateKey) {
        increment("commerceos.notifications.attempts", "template", safeTag(templateKey, "unknown"));
    }

    public void recordAccepted(String templateKey, Duration duration) {
        String safeTemplate = safeTag(templateKey, "unknown");
        increment("commerceos.notifications.accepted", "template", safeTemplate);
        if (registry != null && duration != null && !duration.isNegative()) {
            Timer.builder("commerceos.notifications.delivery_duration")
                    .tag("template", safeTemplate)
                    .register(registry)
                    .record(duration);
        }
    }

    public void recordDevNoop(String templateKey) {
        increment("commerceos.notifications.dev_noop", "template", safeTag(templateKey, "unknown"));
    }

    public void recordRetry(String templateKey, String errorCode) {
        if (registry != null) {
            Counter.builder("commerceos.notifications.retries")
                    .tag("template", safeTag(templateKey, "unknown"))
                    .tag("error_code", safeTag(errorCode, "UNKNOWN"))
                    .register(registry)
                    .increment();
        }
    }

    public void recordDeadLetter(String templateKey, String errorCode) {
        if (registry != null) {
            Counter.builder("commerceos.notifications.dead_letter")
                    .tag("template", safeTag(templateKey, "unknown"))
                    .tag("error_code", safeTag(errorCode, "UNKNOWN"))
                    .register(registry)
                    .increment();
        }
    }

    public void recordAmbiguous(String templateKey) {
        increment("commerceos.notifications.ambiguous", "template", safeTag(templateKey, "unknown"));
    }

    public void recordDeduplicated(String templateKey) {
        increment("commerceos.notifications.deduplicated", "template", safeTag(templateKey, "unknown"));
    }

    public void recordSkipped(String reasonCode) {
        increment("commerceos.notifications.skipped", "reason", safeTag(reasonCode, "UNSPECIFIED"));
    }

    public void recordStaleClaimRejected() {
        if (registry != null) {
            Counter.builder("commerceos.notifications.stale_claim_rejected")
                    .register(registry)
                    .increment();
        }
    }

    public void recordStaleRecovery(boolean confirmedAccepted) {
        increment("commerceos.notifications.stale_recovery", "outcome", confirmedAccepted ? "accepted" : "ambiguous");
    }

    private void increment(String metricName, String tagKey, String tagValue) {
        if (registry != null) {
            Counter.builder(metricName).tag(tagKey, tagValue).register(registry).increment();
        }
    }

    private static String safeTag(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String sanitized = SafeMetadataSanitizer.sanitizeSummary(raw, 48).replaceAll("[^A-Za-z0-9._-]", "_");
        return sanitized.isBlank() ? fallback : sanitized;
    }
}
