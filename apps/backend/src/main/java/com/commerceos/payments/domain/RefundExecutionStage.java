package com.commerceos.payments.domain;

/**
 * Fine-grained durable refund execution stage complementing {@link RefundStatus} to distinguish
 * unclaimed requests, in-flight gateway calls, provider-pending asynchronous refunds, recovery
 * ambiguity, manual operational escalation, and verified terminal completion or failure.
 */
public enum RefundExecutionStage {
    PENDING_CLAIM,
    IN_PROGRESS,
    PROVIDER_PENDING,
    RECONCILIATION_REQUIRED,
    MANUAL_REVIEW_REQUIRED,
    COMPLETED,
    DEFINITIVELY_FAILED
}
