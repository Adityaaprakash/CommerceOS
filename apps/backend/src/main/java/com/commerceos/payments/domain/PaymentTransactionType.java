package com.commerceos.payments.domain;

/**
 * Classification of normalized provider payment events stored in {@code public.payment_transactions}.
 */
public enum PaymentTransactionType {
    AUTHORIZATION,
    CAPTURE,
    FAILED
}
