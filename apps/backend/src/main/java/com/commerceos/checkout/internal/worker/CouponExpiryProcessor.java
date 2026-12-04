package com.commerceos.checkout.internal.worker;

import com.commerceos.checkout.domain.CouponRedemption;
import com.commerceos.checkout.internal.persistence.CouponCounterJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponRedemptionJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponRedemptionJdbcRepository.ExpiryCandidateRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Worker-facing processor discovering expired {@code RESERVED} coupon redemptions per tenant and
 * releasing global + customer capacity inside independent {@code REQUIRES_NEW} PostgreSQL
 * transactions adhering strictly to global lock ordering:
 * {@code coupons (FOR UPDATE) -> coupon_counters (GLOBAL, CUSTOMER FOR UPDATE) -> coupon_redemptions (SKIP LOCKED)}.
 */
@Service
public class CouponExpiryProcessor {

    private static final Logger log = LoggerFactory.getLogger(CouponExpiryProcessor.class);

    private final CouponJdbcRepository couponRepository;
    private final CouponCounterJdbcRepository counterRepository;
    private final CouponRedemptionJdbcRepository redemptionRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MeterRegistry meterRegistry;

    public record TenantCouponExpiryOutcome(int expiredCount, int failedCount, long oldestLagSeconds) {}

    public CouponExpiryProcessor(
            CouponJdbcRepository couponRepository,
            CouponCounterJdbcRepository counterRepository,
            CouponRedemptionJdbcRepository redemptionRepository,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.couponRepository = Objects.requireNonNull(couponRepository, "couponRepository must not be null");
        this.counterRepository = Objects.requireNonNull(counterRepository, "counterRepository must not be null");
        this.redemptionRepository =
                Objects.requireNonNull(redemptionRepository, "redemptionRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public TenantCouponExpiryOutcome expireTenantBatch(UUID tenantId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (batchSize < 1 || batchSize > 200) {
            throw new IllegalArgumentException("batchSize must be between 1 and 200");
        }

        List<UUID> candidateIds = tenantTxExecutor.executeInNewTenantTransaction(
                tenantId, () -> redemptionRepository.findDueExpiredIds(tenantId, batchSize));

        int expiredCount = 0;
        int failedCount = 0;
        for (UUID redemptionId : candidateIds) {
            long startNanos = System.nanoTime();
            try {
                boolean expired = Boolean.TRUE.equals(tenantTxExecutor.executeInNewTenantTransaction(
                        tenantId, () -> expireSingleClaimed(tenantId, redemptionId)));
                if (expired) {
                    expiredCount++;
                    recordMetric("expired", System.nanoTime() - startNanos);
                } else {
                    recordMetric("skipped", System.nanoTime() - startNanos);
                }
            } catch (RuntimeException ex) {
                failedCount++;
                recordMetric("failed", System.nanoTime() - startNanos);
                log.warn(
                        "Failed expiring coupon redemption {} for tenant {}: {}",
                        redemptionId,
                        tenantId,
                        ex.getMessage());
            }
        }

        long remainingLagSeconds = tenantTxExecutor.executeInNewTenantTransaction(
                tenantId, () -> redemptionRepository.findOldestExpiredActiveLagSeconds(tenantId));
        return new TenantCouponExpiryOutcome(expiredCount, failedCount, remainingLagSeconds);
    }

    private boolean expireSingleClaimed(UUID tenantId, UUID redemptionId) {
        Optional<ExpiryCandidateRef> refOpt = redemptionRepository.findDueRefForExpiryClaim(tenantId, redemptionId);
        if (refOpt.isEmpty()) {
            return false;
        }
        ExpiryCandidateRef ref = refOpt.get();

        // Lock parent coupon & counters BEFORE locking redemption row so expiry shares exact same rank order.
        couponRepository.lockById(tenantId, ref.couponId());
        var globalCounter = counterRepository.lockGlobalCounter(tenantId, ref.couponId());
        var customerCounter = ref.verifiedCustomerKey() == null
                ? Optional.<com.commerceos.checkout.domain.CouponCounter>empty()
                : counterRepository.lockCustomerCounter(tenantId, ref.couponId(), ref.verifiedCustomerKey());

        Optional<CouponRedemption> claimed = redemptionRepository.lockDueCandidateSkipLocked(tenantId, redemptionId);
        if (claimed.isEmpty()) {
            return false;
        }

        Instant dbNow = counterRepository.fetchDatabaseClockTimestamp();
        int updated = redemptionRepository.transitionReservedToExpired(tenantId, redemptionId, dbNow, dbNow);
        if (updated != 1) {
            return false;
        }

        if (globalCounter.isPresent()) {
            int gUpdated = counterRepository.decrementReserved(
                    tenantId, globalCounter.get().id(), dbNow);
            if (gUpdated != 1) {
                throw new IllegalStateException(
                        "Failed to decrement global reserved counter for coupon " + ref.couponId());
            }
        }
        if (customerCounter.isPresent()) {
            int cUpdated = counterRepository.decrementReserved(
                    tenantId, customerCounter.get().id(), dbNow);
            if (cUpdated != 1) {
                throw new IllegalStateException(
                        "Failed to decrement customer reserved counter for coupon " + ref.couponId());
            }
        }
        return true;
    }

    private void recordMetric(String outcome, long elapsedNanos) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.checkout.coupon.expiry.redemptions", "outcome", outcome)
                    .increment();
            meterRegistry
                    .timer("commerceos.checkout.coupon.expiry.duration", "outcome", outcome)
                    .record(elapsedNanos, TimeUnit.NANOSECONDS);
        }
    }
}
