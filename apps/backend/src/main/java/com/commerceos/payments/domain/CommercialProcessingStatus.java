package com.commerceos.payments.domain;

/**
 * Durable commercial settlement outcome for an authoritative captured payment transaction.
 */
public enum CommercialProcessingStatus {
    PENDING_PROCESSING,
    CONFIRMED_ORDER,
    LATE_CAPTURE_RECOVERED,
    REFUND_REQUIRED,
    DUPLICATE_EXCESS_CAPTURE,
    IGNORED_NON_CAPTURE;

    public boolean isOrderConfirmed() {
        return this == CONFIRMED_ORDER || this == LATE_CAPTURE_RECOVERED;
    }

    public boolean requiresRefund() {
        return this == REFUND_REQUIRED || this == DUPLICATE_EXCESS_CAPTURE;
    }

    public boolean isTerminal() {
        return this != PENDING_PROCESSING;
    }
}
