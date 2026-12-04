package com.commerceos.checkout.domain;

/**
 * Approved promotion discount types from BR-PROMO-01.
 * {@code FREE_SHIPPING} is reserved in schema/domain vocabulary and activates with shipping charges in Phase 5D.
 */
public enum CouponDiscountType {
    FIXED,
    PERCENTAGE,
    FREE_SHIPPING
}
