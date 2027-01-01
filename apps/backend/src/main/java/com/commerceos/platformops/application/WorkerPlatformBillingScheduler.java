package com.commerceos.platformops.application;

import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
import com.commerceos.shared.observability.WorkerHeartbeatTracker;
import com.commerceos.tenancy.application.TenantDirectory;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Scheduled platform SaaS billing webhook and reconciliation dispatcher active strictly in the
 * {@code worker} profile. Rotates across tenants using keyset pagination and reports heartbeat
 * under {@code billing_reconciliation}.
 */
@Configuration
@Profile("worker")
@EnableScheduling
@ConditionalOnProperty(prefix = "commerceos.worker", name = "scheduling-enabled", havingValue = "true")
public class WorkerPlatformBillingScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkerPlatformBillingScheduler.class);

    private final PlatformBillingReconciliationService reconciliationService;
    private final TenantDirectory tenantDirectory;
    private final PlatformBillingProperties properties;
    private final WorkerHeartbeatTracker heartbeatTracker;
    private final AtomicReference<UUID> lastTenantCursor = new AtomicReference<>();
    private final AtomicBoolean cycleInProgress = new AtomicBoolean(false);
    private final String workerId =
            "billing-worker-" + UUID.randomUUID().toString().substring(0, 8);

    public WorkerPlatformBillingScheduler(
            PlatformBillingReconciliationService reconciliationService,
            TenantDirectory tenantDirectory,
            PlatformBillingProperties properties,
            WorkerHeartbeatTracker heartbeatTracker) {
        this.reconciliationService =
                Objects.requireNonNull(reconciliationService, "reconciliationService must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.heartbeatTracker = Objects.requireNonNull(heartbeatTracker, "heartbeatTracker must not be null");
    }

    @Scheduled(fixedDelayString = "${commerceos.billing.reconciliation.poll-delay-ms:300000}")
    public void pollPlatformBilling() {
        if (!properties.enabled() || !properties.reconciliation().enabled()) {
            return;
        }
        try {
            runBoundedCycle();
            heartbeatTracker.recordSuccess("billing_reconciliation");
        } catch (RuntimeException ex) {
            heartbeatTracker.recordFailure("billing_reconciliation");
            throw ex;
        }
    }

    public int runBoundedCycle() {
        if (!cycleInProgress.compareAndSet(false, true)) {
            return 0;
        }
        try {
            int batchSize = properties.reconciliation().batchSize();
            var whOutcome = reconciliationService.reconcileDueWebhooks(workerId, batchSize);
            int total = whOutcome.processed() + whOutcome.ignored() + whOutcome.reconciliationRequired();

            UUID cursor = lastTenantCursor.get();
            List<UUID> tenants = tenantDirectory.findContinuityTenantIds(batchSize, cursor);
            if (tenants.isEmpty() && cursor != null) {
                lastTenantCursor.set(null);
                tenants = tenantDirectory.findContinuityTenantIds(batchSize, null);
            }
            for (UUID tenantId : tenants) {
                try {
                    var opOutcome = reconciliationService.reconcileTenantOperations(tenantId, workerId, batchSize);
                    var graceOutcome = reconciliationService.processGraceAndPreDebitForTenant(
                            tenantId, workerId, batchSize, java.time.Instant.now());
                    total += opOutcome.reconciled()
                            + opOutcome.escalated()
                            + graceOutcome.graceExpired()
                            + graceOutcome.preDebitQueued();
                } catch (RuntimeException ex) {
                    log.warn("Platform billing reconciliation failed for tenant {}: {}", tenantId, ex.getMessage());
                }
            }
            lastTenantCursor.set(tenants.size() < batchSize ? null : tenants.getLast());
            return total;
        } finally {
            cycleInProgress.set(false);
        }
    }
}
