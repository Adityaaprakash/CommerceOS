package com.commerceos.checkout.internal.worker;

import com.commerceos.checkout.internal.config.CheckoutProperties;
import com.commerceos.checkout.internal.config.CheckoutProperties.CouponExpiryProperties;
import com.commerceos.checkout.internal.worker.CouponExpiryProcessor.TenantCouponExpiryOutcome;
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
 * Scheduled coupon reservation expiry dispatcher active strictly in the {@code worker} execution
 * profile. Mirrors inventory anti-starvation tenant cursor rotation.
 */
@Configuration
@Profile("worker")
@EnableScheduling
@ConditionalOnProperty(prefix = "commerceos.worker", name = "scheduling-enabled", havingValue = "true")
public class WorkerCouponExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkerCouponExpiryScheduler.class);

    private final CouponExpiryProcessor expiryProcessor;
    private final TenantDirectory tenantDirectory;
    private final CouponExpiryProperties expiryProperties;
    private final AtomicReference<UUID> lastPolledTenantCursor = new AtomicReference<>();

    public WorkerCouponExpiryScheduler(
            CouponExpiryProcessor expiryProcessor,
            TenantDirectory tenantDirectory,
            CheckoutProperties checkoutProperties) {
        this.expiryProcessor = Objects.requireNonNull(expiryProcessor, "expiryProcessor must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.expiryProperties = Objects.requireNonNull(checkoutProperties, "checkoutProperties must not be null")
                .couponExpiry();
    }

    @Scheduled(fixedDelayString = "${commerceos.checkout.coupon-expiry.poll-delay-ms:5000}")
    public void pollExpiredCouponReservations() {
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
                TenantCouponExpiryOutcome outcome = expiryProcessor.expireTenantBatch(tenantId, batchSize);
                totalExpired += outcome.expiredCount();
            } catch (RuntimeException ex) {
                log.warn("Coupon expiry poll failed for tenant {}: {}", tenantId, ex.getMessage());
            }
        }
        UUID nextCursor = batchTenants.size() < maxTenants ? null : batchTenants.getLast();
        lastPolledTenantCursor.set(nextCursor);
        return totalExpired;
    }
}
