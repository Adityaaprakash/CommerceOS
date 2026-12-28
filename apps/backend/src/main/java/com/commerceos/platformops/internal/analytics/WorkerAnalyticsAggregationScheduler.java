package com.commerceos.platformops.internal.analytics;

import com.commerceos.shared.observability.WorkerHeartbeatTracker;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Scheduled analytics rollup worker active strictly in the {@code worker} execution profile.
 * API-only pods never execute background daily-metric aggregation polling.
 */
@Configuration
@Profile("worker")
@EnableScheduling
@ConditionalOnProperty(prefix = "commerceos.worker", name = "scheduling-enabled", havingValue = "true")
public class WorkerAnalyticsAggregationScheduler {

    private final AnalyticsAggregationCoordinator coordinator;
    private final WorkerHeartbeatTracker heartbeatTracker;

    public WorkerAnalyticsAggregationScheduler(
            AnalyticsAggregationCoordinator coordinator, WorkerHeartbeatTracker heartbeatTracker) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
        this.heartbeatTracker = Objects.requireNonNull(heartbeatTracker, "heartbeatTracker must not be null");
    }

    @Scheduled(fixedDelayString = "${commerceos.analytics.poll-delay-ms:5000}")
    public void runAnalyticsAggregation() {
        try {
            coordinator.runBoundedCycle();
            heartbeatTracker.recordSuccess("analytics_aggregation");
        } catch (RuntimeException ex) {
            heartbeatTracker.recordFailure("analytics_aggregation");
            throw ex;
        }
    }
}
