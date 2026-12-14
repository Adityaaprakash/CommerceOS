package com.commerceos.payments.domain;

/** Authoritative origin classification for durable {@code public.refunds} records. */
public enum RefundSourceType {
    SYSTEM_LATE_CAPTURE,
    SYSTEM_CANCELLATION,
    EXTERNAL_PROVIDER,
    RETURN_OBLIGATION,
    RETURN_FALLBACK,
    CANCELLATION_REQUEST,
    MERCHANT_MANUAL
}
