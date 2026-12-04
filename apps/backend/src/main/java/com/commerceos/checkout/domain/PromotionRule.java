package com.commerceos.checkout.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable relational promotion rule binding a {@link Coupon} to tenant-scoped products or collections.
 */
public record PromotionRule(
        UUID id,
        UUID tenantId,
        UUID couponId,
        PromotionRuleType ruleType,
        UUID productId,
        UUID collectionId,
        Instant createdAt,
        Instant updatedAt) {

    public PromotionRule {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(couponId, "couponId must not be null");
        Objects.requireNonNull(ruleType, "ruleType must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
