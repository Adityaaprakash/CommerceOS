package com.commerceos.orders.domain;

/** Authoritative resolution lifecycle state for a finalized return item obligation. */
public enum ReturnResolutionObligationStatus {
    PENDING,
    EXCHANGE_CREATED,
    REFUND_FALLBACK_PENDING,
    REFUND_RESERVED,
    RESOLVED,
    CANCELLED
}
