package com.commerceos.checkout.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable coupon usage counter model representing global or verified-customer capacity state.
 */
public record CouponCounter(
        UUID id,
        UUID tenantId,
        UUID couponId,
        CounterScope counterScope,
        String verifiedCustomerKey,
        int reservedCount,
        int redeemedCount,
        int overageRedeemedCount,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public enum CounterScope {
        GLOBAL,
        CUSTOMER
    }

    public CouponCounter {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(couponId, "couponId must not be null");
        Objects.requireNonNull(counterScope, "counterScope must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (reservedCount < 0 || redeemedCount < 0 || overageRedeemedCount < 0) {
            throw new IllegalArgumentException("Coupon counters must not be negative.");
        }
    }

    public long totalCommittedOrdinary() {
        return (long) reservedCount + (long) redeemedCount;
    }

    public Integer remainingCapacity(Integer cap) {
        if (cap == null) {
            return null;
        }
        long remaining = (long) cap - totalCommittedOrdinary();
        if (remaining <= 0L) {
            return 0;
        }
        return remaining > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) remaining;
    }

    public boolean hasOrdinaryCapacityForNext(Integer cap) {
        return cap == null || totalCommittedOrdinary() < cap.longValue();
    }
}
