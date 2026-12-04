package com.commerceos.checkout.domain;

/**
 * Persisted merchant lifecycle states for {@link Coupon}. Time-window expiration is evaluated dynamically.
 */
public enum CouponStatus {
    DRAFT,
    ACTIVE,
    ARCHIVED
}
