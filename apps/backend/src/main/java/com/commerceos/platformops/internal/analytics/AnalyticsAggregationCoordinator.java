package com.commerceos.platformops.internal.analytics;

import com.commerceos.platformops.internal.analytics.DailyMetricsJdbcRepository.DirtyBucketBatchOutcome;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

/**
 * Bounded coordinator draining dirty {@code UTC} and {@code Asia/Kolkata} analytics watermarks per
 * tenant without full-table scans, intra-JVM overlapping cycles, or cross-tenant failure leakage.
 */
@Service
@EnableConfigurationProperties(AnalyticsProperties.class)
public class AnalyticsAggregationCoordinator {

    private static final Logger log = LoggerFactory.getLogger(AnalyticsAggregationCoordinator.class);

    private final AnalyticsProperties properties;
    private final TenantDirectory tenantDirectory;
    private final DailyMetricsJdbcRepository dailyMetricsRepository;
    private final AnalyticsMetrics metrics;
    private final Clock clock;
    private final AtomicReference<UUID> lastTenantCursor = new AtomicReference<>();
    private final AtomicBoolean cycleInProgress = new AtomicBoolean(false);

    public AnalyticsAggregationCoordinator(
            AnalyticsProperties properties,
            TenantDirectory tenantDirectory,
            DailyMetricsJdbcRepository dailyMetricsRepository,
            AnalyticsMetrics metrics,
            Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.dailyMetricsRepository =
                Objects.requireNonNull(dailyMetricsRepository, "dailyMetricsRepository must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public record AnalyticsCycleOutcome(
            boolean executed,
            int tenantsVisited,
            int utcBucketsAggregated,
            int istBucketsAggregated,
            int tenantFailures) {

        public static AnalyticsCycleOutcome skipped() {
            return new AnalyticsCycleOutcome(false, 0, 0, 0, 0);
        }

        public int totalBuckets() {
            return utcBucketsAggregated + istBucketsAggregated;
        }
    }

    public AnalyticsCycleOutcome runBoundedCycle() {
        if (!properties.aggregationEnabled() || !cycleInProgress.compareAndSet(false, true)) {
            return AnalyticsCycleOutcome.skipped();
        }
        Instant cycleStart = clock.instant();
        try {
            UUID cursor = lastTenantCursor.get();
            List<UUID> batch = tenantDirectory.findContinuityTenantIds(properties.maxTenantsPerCycle(), cursor);
            if (batch.isEmpty() && cursor != null) {
                lastTenantCursor.set(null);
                batch = tenantDirectory.findContinuityTenantIds(properties.maxTenantsPerCycle(), null);
            }
            if (batch.isEmpty()) {
                metrics.recordCycleExecution("cycle", Duration.between(cycleStart, clock.instant()));
                metrics.recordSuccessTimestamp(clock.instant());
                return new AnalyticsCycleOutcome(true, 0, 0, 0, 0);
            }

            int utcTotal = 0;
            int istTotal = 0;
            int failures = 0;
            for (UUID tenantId : batch) {
                try {
                    DirtyBucketBatchOutcome outcome = aggregateTenantOnce(tenantId);
                    utcTotal += outcome.utcBucketsAggregated();
                    istTotal += outcome.istBucketsAggregated();
                } catch (RuntimeException ex) {
                    failures++;
                    metrics.recordFailure("tenant", ex.getClass().getSimpleName());
                    log.warn(
                            "Analytics aggregation step failed for tenant={}: {}",
                            tenantId,
                            ex.getClass().getSimpleName());
                }
            }
            lastTenantCursor.set(batch.size() < properties.maxTenantsPerCycle() ? null : batch.getLast());
            metrics.recordCycleExecution("cycle", Duration.between(cycleStart, clock.instant()));
            metrics.recordSuccessTimestamp(clock.instant());
            return new AnalyticsCycleOutcome(true, batch.size(), utcTotal, istTotal, failures);
        } finally {
            cycleInProgress.set(false);
        }
    }

    public DirtyBucketBatchOutcome runForTenant(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (!properties.aggregationEnabled()) {
            return new DirtyBucketBatchOutcome(0, 0);
        }
        DirtyBucketBatchOutcome total = drainTenantDirtyBuckets(tenantId);
        metrics.recordSuccessTimestamp(clock.instant());
        return total;
    }

    private DirtyBucketBatchOutcome drainTenantDirtyBuckets(UUID tenantId) {
        int utc = 0;
        int ist = 0;
        for (int pass = 0; pass < 50; pass++) {
            DirtyBucketBatchOutcome batch = aggregateTenantOnce(tenantId);
            utc += batch.utcBucketsAggregated();
            ist += batch.istBucketsAggregated();
            if (batch.totalBuckets() < properties.bucketBatchSize()) {
                break;
            }
        }
        return new DirtyBucketBatchOutcome(utc, ist);
    }

    private DirtyBucketBatchOutcome aggregateTenantOnce(UUID tenantId) {
        Instant stepStart = clock.instant();
        DirtyBucketBatchOutcome outcome = dailyMetricsRepository.aggregateDirtyBucketsForTenant(
                tenantId,
                properties.bucketBatchSize(),
                properties.defaultDefinitionVersion(),
                DailyMetricAggregationPolicy.DEFAULT_CURRENCY,
                stepStart);
        metrics.recordBucketsAggregated(AnalyticsTimezone.UTC, outcome.utcBucketsAggregated());
        metrics.recordBucketsAggregated(AnalyticsTimezone.ASIA_KOLKATA, outcome.istBucketsAggregated());
        metrics.recordCycleExecution("tenant", Duration.between(stepStart, clock.instant()));
        return outcome;
    }
}
