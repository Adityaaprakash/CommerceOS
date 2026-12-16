package com.commerceos.platformops.internal.analytics;

/** Normalized analytical fact classifications stored in {@code public.commerce_events}. */
public enum CommerceEventType {
    ORDER_CONFIRMED,
    REPLACEMENT_ORDER_CONFIRMED,
    PAYMENT_CAPTURED,
    COD_COLLECTED,
    ORDER_CANCELLED,
    REFUND_SUCCEEDED,
    NON_FINANCIAL_LIFECYCLE
}
