package com.commerceos.platformops.internal.outbox;

import com.commerceos.shared.observability.WorkerHeartbeatTracker;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Scheduled outbox dispatcher active strictly in the {@code worker} execution profile.
 * Executes {@link OutboxScope#PLATFORM} polling and bounded anti-starvation cursor-paginated
 * {@link OutboxScope#TENANT} polling via per-tenant {@code FORCE ROW LEVEL SECURITY} transactions.
 */
@Configuration
@Profile("worker")
@EnableScheduling
@ConditionalOnProperty(prefix = "commerceos.worker", name = "scheduling-enabled", havingValue = "true")
public class WorkerOutboxScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkerOutboxScheduler.class);

    private final OutboxCoordinator outboxCoordinator;
    private final TenantDirectory tenantDirectory;
    private final String workerInstanceId;
    private final boolean tenantOutboxEnabled;
    private final int maxTenantsPerCycle;
    private final int perTenantBatchSize;
    private final Duration leaseDuration;
    private final WorkerHeartbeatTracker heartbeatTracker;
    private final AtomicReference<UUID> lastPolledTenantCursor = new AtomicReference<>();

    public WorkerOutboxScheduler(
            OutboxCoordinator outboxCoordinator,
            TenantDirectory tenantDirectory,
            boolean tenantOutboxEnabled,
            int maxTenantsPerCycle,
            int perTenantBatchSize,
            long leaseSeconds) {
        this(
                outboxCoordinator,
                tenantDirectory,
                tenantOutboxEnabled,
                maxTenantsPerCycle,
                perTenantBatchSize,
                leaseSeconds,
                null);
    }

    @Autowired
    public WorkerOutboxScheduler(
            OutboxCoordinator outboxCoordinator,
            TenantDirectory tenantDirectory,
            @Value("${commerceos.worker.tenant-outbox-enabled:true}") boolean tenantOutboxEnabled,
            @Value("${commerceos.worker.tenant-outbox-max-tenants-per-cycle:50}") int maxTenantsPerCycle,
            @Value("${commerceos.worker.tenant-outbox-batch-size:10}") int perTenantBatchSize,
            @Value("${commerceos.worker.outbox-lease-seconds:30}") long leaseSeconds,
            WorkerHeartbeatTracker heartbeatTracker) {
        this.outboxCoordinator = Objects.requireNonNull(outboxCoordinator, "outboxCoordinator must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        if (maxTenantsPerCycle < 1 || maxTenantsPerCycle > 500) {
            throw new IllegalArgumentException("maxTenantsPerCycle must be between 1 and 500");
        }
        if (perTenantBatchSize < 1 || perTenantBatchSize > 100) {
            throw new IllegalArgumentException("perTenantBatchSize must be between 1 and 100");
        }
        if (leaseSeconds < 1L) {
            throw new IllegalArgumentException("leaseSeconds must be >= 1");
        }
        this.tenantOutboxEnabled = tenantOutboxEnabled;
        this.maxTenantsPerCycle = maxTenantsPerCycle;
        this.perTenantBatchSize = perTenantBatchSize;
        this.leaseDuration = Duration.ofSeconds(leaseSeconds);
        this.heartbeatTracker = heartbeatTracker;
        this.workerInstanceId = "worker-" + UUID.randomUUID();
    }

    @Scheduled(fixedDelayString = "${commerceos.worker.outbox-poll-delay-ms:5000}")
    public void pollPlatformOutbox() {
        try {
            outboxCoordinator.processOnce(OutboxScope.PLATFORM, workerInstanceId);
            if (heartbeatTracker != null) {
                heartbeatTracker.recordSuccess("outbox");
            }
        } catch (RuntimeException ex) {
            if (heartbeatTracker != null) {
                heartbeatTracker.recordFailure("outbox");
            }
            throw ex;
        }
    }

    @Scheduled(fixedDelayString = "${commerceos.worker.outbox-poll-delay-ms:5000}")
    public void pollTenantOutboxes() {
        if (!tenantOutboxEnabled) {
            return;
        }
        runBoundedTenantPollCycle();
    }

    public int runBoundedTenantPollCycle() {
        UUID cursor = lastPolledTenantCursor.get();
        List<UUID> batchTenants = tenantDirectory.findPollableTenantIds(maxTenantsPerCycle, cursor);
        if (batchTenants.isEmpty() && cursor != null) {
            lastPolledTenantCursor.set(null);
            batchTenants = tenantDirectory.findPollableTenantIds(maxTenantsPerCycle, null);
        }
        if (batchTenants.isEmpty()) {
            return 0;
        }
        int totalProcessed = 0;
        for (UUID tenantId : batchTenants) {
            try {
                totalProcessed += outboxCoordinator.processTenantOnce(
                        tenantId, workerInstanceId, perTenantBatchSize, leaseDuration);
            } catch (RuntimeException ex) {
                log.warn(
                        "Bounded tenant outbox cycle failed for tenant={}: {}",
                        tenantId,
                        ex.getClass().getSimpleName());
            }
        }
        if (batchTenants.size() < maxTenantsPerCycle) {
            lastPolledTenantCursor.set(null);
        } else {
            lastPolledTenantCursor.set(batchTenants.getLast());
        }
        return totalProcessed;
    }
}
