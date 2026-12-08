package com.commerceos.payments.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable financial refund obligation and execution record stored in {@code public.refunds}.
 * Supports Phase 6C.4 automatic exception obligations, Phase 6C.5 durable provider execution
 * & reconciliation, and future Phase 7C cumulative refund cap protection.
 */
public record RefundRecord(
        UUID id,
        UUID tenantId,
        UUID orderId,
        UUID paymentTransactionId,
        UUID connectionId,
        String providerPaymentId,
        PaymentMode mode,
        String expectedExternalAccountId,
        RefundChannel refundChannel,
        String operationKey,
        String providerReceipt,
        String providerRefundId,
        long amountPaise,
        String currency,
        RefundStatus status,
        RefundExecutionStage executionStage,
        RefundOutcomeUncertainty outcomeUncertainty,
        String providerRefundStatus,
        boolean exceptionRequired,
        String reasonCode,
        String reason,
        String initiatedBy,
        int attempts,
        int maxAttempts,
        Instant nextRetryAt,
        String leaseOwner,
        long leaseGeneration,
        Instant leaseUntil,
        String lastErrorCode,
        String lastError,
        Instant lastReconciledAt,
        Instant resolvedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public static final String SYSTEM_CAPTURE_PROCESSOR_INITIATOR = "SYSTEM_CAPTURE_PROCESSOR";
    public static final String EXTERNAL_PROVIDER_INITIATOR = "EXTERNAL_PROVIDER";

    public RefundRecord {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(refundChannel, "refundChannel must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(executionStage, "executionStage must not be null");
        Objects.requireNonNull(outcomeUncertainty, "outcomeUncertainty must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (amountPaise <= 0 || maxAttempts < 1 || version < 1 || attempts < 0 || leaseGeneration < 0) {
            throw new IllegalArgumentException("RefundRecord numeric invariants violated");
        }
        if (!"INR".equals(currency)) {
            throw new IllegalArgumentException("Only INR currency is supported in v1");
        }
        if ((leaseOwner == null) != (leaseUntil == null)) {
            throw new IllegalArgumentException("leaseOwner and leaseUntil must both be set or both be null");
        }
        if (providerReceipt != null && (providerReceipt.isBlank() || providerReceipt.length() > 40)) {
            throw new IllegalArgumentException("providerReceipt must be non-blank and <= 40 characters");
        }
    }

    /**
     * Generates a deterministic, PII-free Razorpay-compliant refund receipt (35 characters <= 40 max)
     * tied immutably to the durable {@code refunds.id} before any external network I/O.
     */
    public static String deriveProviderReceipt(UUID refundId) {
        Objects.requireNonNull(refundId, "refundId must not be null");
        return "rf_" + refundId.toString().replace("-", "");
    }

    public boolean countsTowardCumulativeCommitment() {
        return status != RefundStatus.FAILED || outcomeUncertainty != RefundOutcomeUncertainty.NONE;
    }

    public boolean isTerminal() {
        return status == RefundStatus.SUCCEEDED
                || (status == RefundStatus.FAILED && outcomeUncertainty == RefundOutcomeUncertainty.NONE);
    }

    public boolean isSystemExceptionRefund() {
        return SYSTEM_CAPTURE_PROCESSOR_INITIATOR.equals(initiatedBy) && refundChannel == RefundChannel.GATEWAY;
    }

    public boolean isExternalObservation() {
        return EXTERNAL_PROVIDER_INITIATOR.equals(initiatedBy);
    }

    public static boolean isValidTransition(RefundStatus from, RefundStatus to) {
        Objects.requireNonNull(from, "from status must not be null");
        Objects.requireNonNull(to, "to status must not be null");
        return switch (from) {
            case REQUESTED -> true;
            case SUBMITTED -> to != RefundStatus.REQUESTED;
            case SUCCEEDED -> to == RefundStatus.SUCCEEDED;
            case FAILED -> to == RefundStatus.FAILED;
        };
    }
}
