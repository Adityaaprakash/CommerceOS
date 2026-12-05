package com.commerceos.checkout.domain;

/**
 * Lifecycle states of a shopping cart persisted in {@code public.carts}.
 */
public enum CartStatus {
    ACTIVE,
    MERGED,
    CONVERTED,
    EXPIRED
}
