package com.commerceos.checkout.domain;

/**
 * Persisted reservation and consumption lifecycle states for {@link CouponRedemption}.
 */
public enum CouponRedemptionState {
    RESERVED,
    REDEEMED,
    RELEASED,
    EXPIRED
}
