package com.commerceos.payments.application;

import com.commerceos.payments.application.PaymentReconciliationService.ReconcileCycleOutcome;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.config.PaymentProperties.ReconciliationConfig;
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
 * Scheduled durable payment reconciliation dispatcher active strictly in the {@code worker}
 * execution profile. Rotates across {@code ACTIVE}, {@code RESTRICTED}, {@code SUSPENDED}, and
 * {@code ARCHIVED} tenants via keyset cursor pagination without starving small/large tenants.
 */
@Configuration
@Profile("worker")
@EnableScheduling
@ConditionalOnProperty(prefix = "commerceos.worker", name = "scheduling-enabled", havingValue = "true")
public class WorkerPaymentReconciliationScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkerPaymentReconciliationScheduler.class);

    private final PaymentReconciliationService reconciliationService;
    private final TenantDirectory tenantDirectory;
    private final ReconciliationConfig config;
    private final WorkerHeartbeatTracker heartbeatTracker;
    private final AtomicReference<UUID> lastPolledTenantCursor = new AtomicReference<>();
    private final AtomicBoolean cycleInProgress = new AtomicBoolean(false);
    private final String workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);

    public WorkerPaymentReconciliationScheduler(
            PaymentReconciliationService reconciliationService,
            TenantDirectory tenantDirectory,
            PaymentProperties paymentProperties,
            WorkerHeartbeatTracker heartbeatTracker) {
        this.reconciliationService =
                Objects.requireNonNull(reconciliationService, "reconciliationService must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.config = Objects.requireNonNull(paymentProperties, "paymentProperties must not be null")
                .reconciliation();
        this.heartbeatTracker = Objects.requireNonNull(heartbeatTracker, "heartbeatTracker must not be null");
    }

    @Scheduled(fixedDelayString = "${commerceos.payments.reconciliation.poll-delay-ms:300000}")
    public void pollPaymentReconciliation() {
        if (!config.enabled()) {
            return;
        }
        try {
            runBoundedReconciliationCycle();
            heartbeatTracker.recordSuccess("payment_reconciliation");
        } catch (RuntimeException ex) {
            heartbeatTracker.recordFailure("payment_reconciliation");
            throw ex;
        }
    }

    public int runBoundedReconciliationCycle() {
        if (!cycleInProgress.compareAndSet(false, true)) {
            return 0;
        }
        try {
            int maxTenants = config.maxTenantsPerCycle();
            int batchSize = config.perTenantBatchSize();

            UUID cursor = lastPolledTenantCursor.get();
            List<UUID> batchTenants = tenantDirectory.findContinuityTenantIds(maxTenants, cursor);
            if (batchTenants.isEmpty() && cursor != null) {
                lastPolledTenantCursor.set(null);
                batchTenants = tenantDirectory.findContinuityTenantIds(maxTenants, null);
            }
            if (batchTenants.isEmpty()) {
                return 0;
            }

            int totalRecovered = 0;
            for (UUID tenantId : batchTenants) {
                try {
                    ReconcileCycleOutcome outcome =
                            reconciliationService.reconcileTenant(tenantId, workerId, batchSize);
                    totalRecovered += outcome.webhooksProcessed()
                            + outcome.pendingTransactionsResolved()
                            + outcome.attemptsRecoveredToCapture()
                            + outcome.refundOutcome().executedSucceeded()
                            + outcome.refundOutcome().reconciledResolved();
                } catch (RuntimeException ex) {
                    log.warn("Payment reconciliation poll failed for tenant {}: {}", tenantId, ex.getMessage());
                }
            }
            UUID nextCursor = batchTenants.size() < maxTenants ? null : batchTenants.getLast();
            lastPolledTenantCursor.set(nextCursor);
            return totalRecovered;
        } finally {
            cycleInProgress.set(false);
        }
    }
}
