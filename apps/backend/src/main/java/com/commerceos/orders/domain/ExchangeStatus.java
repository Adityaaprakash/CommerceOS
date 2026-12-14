package com.commerceos.orders.domain;

/** Lifecycle state of a post-return equal-price exchange request and linked replacement order. */
public enum ExchangeStatus {
    REQUESTED,
    RESERVED,
    REPLACEMENT_CREATED,
    STOCK_UNAVAILABLE_REFUND_FALLBACK,
    COMPLETED,
    CANCELLED
}
