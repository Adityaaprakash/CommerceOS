package com.commerceos.inventory.application;

import com.commerceos.inventory.application.ReservationExpiryProcessor.TenantExpiryOutcome;
import com.commerceos.inventory.internal.config.InventoryProperties;
import com.commerceos.inventory.internal.config.InventoryProperties.ReservationExpiryProperties;
import com.commerceos.tenancy.application.TenantDirectory;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Scheduled reservation hold expiry dispatcher active strictly in the {@code worker} execution
 * profile. Uses anti-starvation cursor rotation across pollable tenants and bounded batches.
 */
@Configuration
@Profile("worker")
@EnableScheduling
@ConditionalOnProperty(prefix = "commerceos.worker", name = "scheduling-enabled", havingValue = "true")
public class WorkerReservationExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkerReservationExpiryScheduler.class);

    private final ReservationExpiryProcessor expiryProcessor;
    private final TenantDirectory tenantDirectory;
    private final ReservationExpiryProperties expiryProperties;
    private final AtomicReference<UUID> lastPolledTenantCursor = new AtomicReference<>();

    public WorkerReservationExpiryScheduler(
            ReservationExpiryProcessor expiryProcessor,
            TenantDirectory tenantDirectory,
            InventoryProperties inventoryProperties) {
        this.expiryProcessor = Objects.requireNonNull(expiryProcessor, "expiryProcessor must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.expiryProperties = Objects.requireNonNull(inventoryProperties, "inventoryProperties must not be null")
                .reservationExpiry();
    }

    @Scheduled(fixedDelayString = "${commerceos.inventory.reservation-expiry.poll-delay-ms:5000}")
    public void pollExpiredReservations() {
        if (!expiryProperties.enabled()) {
            return;
        }
        runBoundedExpiryCycle();
    }

    public int runBoundedExpiryCycle() {
        int maxTenants = expiryProperties.maxTenantsPerCycle();
        int batchSize = expiryProperties.perTenantBatchSize();

        UUID cursor = lastPolledTenantCursor.get();
        List<UUID> batchTenants = tenantDirectory.findContinuityTenantIds(maxTenants, cursor);
        if (batchTenants.isEmpty() && cursor != null) {
            lastPolledTenantCursor.set(null);
            batchTenants = tenantDirectory.findContinuityTenantIds(maxTenants, null);
        }
        if (batchTenants.isEmpty()) {
            return 0;
        }

        int totalExpired = 0;
        for (UUID tenantId : batchTenants) {
            try {
                TenantExpiryOutcome outcome = expiryProcessor.expireTenantBatch(tenantId, batchSize);
                totalExpired += outcome.expiredCount();
            } catch (RuntimeException ex) {
                log.warn("Reservation expiry poll failed for tenant {}: {}", tenantId, ex.getMessage());
            }
        }
        UUID nextCursor = batchTenants.size() < maxTenants ? null : batchTenants.getLast();
        lastPolledTenantCursor.set(nextCursor);
        return totalExpired;
    }
}
