package com.commerceos.payments.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable refund-required financial obligation persisted atomically in {@code public.refunds}
 * upon unrecoverable late capture, distinct excess capture, or non-recoverable capture anomaly
 * for Phase 6C.5 automatic provider execution.
 */
public record RefundRecord(
        UUID id,
        UUID tenantId,
        UUID orderId,
        UUID paymentTransactionId,
        UUID connectionId,
        String providerPaymentId,
        RefundChannel refundChannel,
        String operationKey,
        String providerRefundId,
        long amountPaise,
        String currency,
        RefundStatus status,
        String reasonCode,
        String reason,
        String initiatedBy,
        int attempts,
        int maxAttempts,
        Instant nextRetryAt,
        String leaseOwner,
        long leaseGeneration,
        Instant leaseUntil,
        String lastError,
        Instant resolvedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public RefundRecord {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(refundChannel, "refundChannel must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (amountPaise <= 0 || maxAttempts < 1 || version < 1 || attempts < 0) {
            throw new IllegalArgumentException("RefundRecord numeric invariants violated");
        }
        if (!"INR".equals(currency)) {
            throw new IllegalArgumentException("Only INR currency is supported in v1");
        }
    }
}
