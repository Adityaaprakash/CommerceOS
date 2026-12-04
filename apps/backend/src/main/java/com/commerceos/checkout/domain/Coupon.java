package com.commerceos.checkout.domain;

import com.commerceos.shared.money.Money;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable tenant-scoped coupon definition domain model.
 */
public record Coupon(
        UUID id,
        UUID tenantId,
        String normalizedCode,
        String name,
        String description,
        CouponDiscountType discountType,
        Long discountAmountPaise,
        Integer discountRateBps,
        Long maxDiscountPaise,
        Long minSubtotalPaise,
        String currency,
        Instant validFrom,
        Instant validUntil,
        Integer usageCap,
        Integer perCustomerCap,
        boolean appliesToAll,
        boolean verifiedCustomerRequired,
        CouponStatus status,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public Coupon {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(normalizedCode, "normalizedCode must not be null");
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(discountType, "discountType must not be null");
        Objects.requireNonNull(validFrom, "validFrom must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        currency = currency == null ? Money.INR : currency;
    }

    public boolean isValidAt(Instant instant) {
        Objects.requireNonNull(instant, "instant must not be null");
        return status == CouponStatus.ACTIVE
                && !instant.isBefore(validFrom)
                && (validUntil == null || instant.isBefore(validUntil));
    }
}
