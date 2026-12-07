package com.commerceos.payments.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable snapshot projection of a tenant payment attempt coordinating leased gateway order
 * creation, timeout reconciliation, callback verification, and Phase 6C handoff compatibility.
 */
public record PaymentAttempt(
        UUID id,
        UUID tenantId,
        UUID orderId,
        UUID connectionId,
        String connectionRef,
        long credentialVersion,
        PaymentProvider provider,
        PaymentMode mode,
        String expectedExternalAccountId,
        int attemptNumber,
        String localOperationKey,
        String requestHash,
        String providerOrderId,
        String providerPaymentId,
        String providerPaymentStatus,
        boolean signatureVerified,
        Instant verifiedAt,
        PaymentAttemptState state,
        PaymentOutcomeUncertainty outcomeUncertainty,
        long expectedAmountPaise,
        String currency,
        String leaseOwner,
        long leaseGeneration,
        Instant leaseUntil,
        int reconcileAttempts,
        boolean providerOrderCreated,
        String failureCode,
        String failureReason,
        Instant expiresAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public PaymentAttempt {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(outcomeUncertainty, "outcomeUncertainty must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (attemptNumber < 1 || expectedAmountPaise <= 0 || credentialVersion < 1 || version < 1) {
            throw new IllegalArgumentException("PaymentAttempt numeric invariants violated");
        }
        if (!"INR".equals(currency)) {
            throw new IllegalArgumentException("Only INR currency is supported in v1");
        }
    }

    public boolean isLeaseExpired(Instant dbNow) {
        Objects.requireNonNull(dbNow, "dbNow must not be null");
        return leaseUntil != null && !dbNow.isBefore(leaseUntil);
    }

    public boolean isAttemptExpired(Instant dbNow) {
        Objects.requireNonNull(dbNow, "dbNow must not be null");
        return !dbNow.isBefore(expiresAt);
    }
}
