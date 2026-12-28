package com.commerceos.platformops.internal.retention;

import com.commerceos.shared.observability.WorkerHeartbeatTracker;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Scheduled retention worker active strictly in the {@code worker} execution profile.
 * API-only pods never run background session, idempotency, or webhook redaction sweeps.
 */
@Configuration
@Profile("worker")
@EnableScheduling
@ConditionalOnProperty(prefix = "commerceos.worker", name = "scheduling-enabled", havingValue = "true")
public class WorkerRetentionScheduler {

    private final RetentionCoordinator retentionCoordinator;
    private final WorkerHeartbeatTracker heartbeatTracker;

    public WorkerRetentionScheduler(
            RetentionCoordinator retentionCoordinator, WorkerHeartbeatTracker heartbeatTracker) {
        this.retentionCoordinator =
                Objects.requireNonNull(retentionCoordinator, "retentionCoordinator must not be null");
        this.heartbeatTracker = Objects.requireNonNull(heartbeatTracker, "heartbeatTracker must not be null");
    }

    @Scheduled(fixedDelayString = "${commerceos.retention.poll-delay-ms:3600000}")
    public void runRetentionMaintenance() {
        try {
            retentionCoordinator.runBoundedCycle();
            heartbeatTracker.recordSuccess("retention");
        } catch (RuntimeException ex) {
            heartbeatTracker.recordFailure("retention");
            throw ex;
        }
    }
}
