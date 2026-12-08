package com.commerceos.payments.domain;

/**
 * Authoritative origin that established a {@link PaymentTransaction} record.
 */
public enum PaymentTransactionSource {
    VERIFY_API,
    WEBHOOK,
    RECONCILIATION
}
