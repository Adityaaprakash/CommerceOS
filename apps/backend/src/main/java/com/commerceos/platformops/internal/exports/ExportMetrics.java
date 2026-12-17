package com.commerceos.platformops.internal.exports;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Low-cardinality operational metrics for merchant CSV export jobs, retries, downloads, and
 * retention cleanup (zero tenant IDs, job IDs, URLs, or personal data in tags).
 */
@Component
public class ExportMetrics {

    private final MeterRegistry meterRegistry;

    public ExportMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
    }

    public void recordRequested(ExportJobType type) {
        Counter.builder("commerceos.exports.jobs.requested")
                .tag("type", type.name())
                .register(meterRegistry)
                .increment();
    }

    public void recordCompleted(ExportJobType type, int rowCount, long byteSize, Duration duration) {
        Counter.builder("commerceos.exports.jobs.completed")
                .tag("type", type.name())
                .register(meterRegistry)
                .increment();
        DistributionSummary.builder("commerceos.exports.rows")
                .tag("type", type.name())
                .register(meterRegistry)
                .record(rowCount);
        DistributionSummary.builder("commerceos.exports.bytes")
                .tag("type", type.name())
                .register(meterRegistry)
                .record(byteSize);
        Timer.builder("commerceos.exports.generation.duration")
                .tag("type", type.name())
                .register(meterRegistry)
                .record(duration);
    }

    public void recordRetried(ExportJobType type, String reasonCode) {
        Counter.builder("commerceos.exports.jobs.retried")
                .tag("type", type.name())
                .tag("reason", sanitizeTag(reasonCode))
                .register(meterRegistry)
                .increment();
    }

    public void recordFailed(ExportJobType type, String reasonCode) {
        Counter.builder("commerceos.exports.jobs.failed")
                .tag("type", type.name())
                .tag("reason", sanitizeTag(reasonCode))
                .register(meterRegistry)
                .increment();
    }

    public void recordDownloadIssued(ExportJobType type) {
        Counter.builder("commerceos.exports.downloads.issued")
                .tag("type", type.name())
                .register(meterRegistry)
                .increment();
    }

    public void recordArtifactsCleaned(int count) {
        if (count > 0) {
            Counter.builder("commerceos.exports.artifacts.cleaned")
                    .register(meterRegistry)
                    .increment(count);
        }
    }

    private static String sanitizeTag(String raw) {
        if (raw == null || raw.isBlank()) {
            return "UNKNOWN";
        }
        String cleaned = raw.trim().replaceAll("[^A-Z0-9_]", "_");
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned;
    }
}
