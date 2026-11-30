package com.commerceos.shared.security;

/**
 * Strictly isolated authentication audiences across storefront shoppers, global merchant users,
 * and platform operators (ADR-003).
 */
public enum AuthAudience {
    SHOPPER,
    MERCHANT,
    PLATFORM
}
