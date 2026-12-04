package com.commerceos.checkout.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable coupon reservation/redemption accounting record model.
 */
public record CouponRedemption(
        UUID id,
        UUID tenantId,
        UUID couponId,
        UUID customerId,
        String verifiedCustomerKey,
        UUID orderId,
        String operationKey,
        String requestHash,
        String couponCodeSnapshot,
        long couponVersionSnapshot,
        CouponDiscountType discountTypeSnapshot,
        long eligibleBasisPaise,
        long discountAmountPaise,
        String currency,
        CouponRedemptionState state,
        boolean overageFlag,
        String releaseReason,
        Instant anonymizedAt,
        Instant reservedAt,
        Instant expiresAt,
        Instant redeemedAt,
        Instant releasedAt,
        Instant expiredAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public CouponRedemption {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(couponId, "couponId must not be null");
        Objects.requireNonNull(operationKey, "operationKey must not be null");
        Objects.requireNonNull(requestHash, "requestHash must not be null");
        Objects.requireNonNull(couponCodeSnapshot, "couponCodeSnapshot must not be null");
        Objects.requireNonNull(discountTypeSnapshot, "discountTypeSnapshot must not be null");
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(reservedAt, "reservedAt must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
