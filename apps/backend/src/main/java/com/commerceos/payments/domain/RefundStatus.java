package com.commerceos.payments.domain;

/**
 * Refund lifecycle state aligned with {@code DATABASE_DESIGN.md} and {@code BUSINESS_RULES.md}.
 * Phase 6C.4 creates {@code REQUESTED} obligations only; Phase 6C.5 executes provider refunds.
 */
public enum RefundStatus {
    REQUESTED,
    SUBMITTED,
    SUCCEEDED,
    FAILED
}
