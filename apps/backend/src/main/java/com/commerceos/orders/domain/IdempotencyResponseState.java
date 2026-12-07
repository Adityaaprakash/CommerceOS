package com.commerceos.orders.domain;

/** Lifecycle state of a tenant-scoped {@code public.idempotency_records} entry. */
public enum IdempotencyResponseState {
    IN_PROGRESS,
    COMPLETED,
    FAILED
}
