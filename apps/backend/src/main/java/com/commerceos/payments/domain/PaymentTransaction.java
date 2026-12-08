package com.commerceos.payments.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable snapshot projection of a tenant {@code public.payment_transactions} record tracking
 * distinct provider payments and their durable commercial processing status.
 */
public record PaymentTransaction(
        UUID id,
        UUID tenantId,
        UUID orderId,
        UUID attemptId,
        UUID connectionId,
        String expectedExternalAccountId,
        PaymentMode mode,
        PaymentProvider provider,
        String providerOrderId,
        String providerPaymentId,
        PaymentTransactionType type,
        long amountPaise,
        String currency,
        String providerState,
        boolean signatureVerified,
        PaymentTransactionSource authoritativeSource,
        String providerEventId,
        CommercialProcessingStatus commercialStatus,
        String exceptionCode,
        String exceptionReason,
        Instant occurredAt,
        Instant resolvedAt,
        String leaseOwner,
        long leaseGeneration,
        Instant leaseUntil,
        int reconcileAttempts,
        Instant nextReconcileAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public PaymentTransaction {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(authoritativeSource, "authoritativeSource must not be null");
        Objects.requireNonNull(commercialStatus, "commercialStatus must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (amountPaise <= 0 || version < 1 || reconcileAttempts < 0) {
            throw new IllegalArgumentException("PaymentTransaction numeric invariants violated");
        }
        if (!"INR".equals(currency)) {
            throw new IllegalArgumentException("Only INR currency is supported in v1");
        }
    }
}
