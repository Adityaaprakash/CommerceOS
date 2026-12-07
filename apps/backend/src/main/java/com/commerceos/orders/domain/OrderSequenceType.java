package com.commerceos.orders.domain;

/** Sequence families managed in {@code public.sequence_counters} (BR-MONEY-05 / ADR-009). */
public enum OrderSequenceType {
    ORDER,
    INVOICE,
    CREDIT_NOTE
}
