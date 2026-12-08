package com.commerceos.payments.domain;

/**
 * Approved refund execution channel for {@code public.refunds}.
 */
public enum RefundChannel {
    GATEWAY,
    BANK_TRANSFER,
    UPI_PAYOUT
}
