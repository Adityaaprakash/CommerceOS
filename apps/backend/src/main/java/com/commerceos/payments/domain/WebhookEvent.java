package com.commerceos.payments.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable snapshot of an authenticated, deduplicated provider webhook event stored in
 * {@code public.webhook_events}.
 */
public record WebhookEvent(
        UUID id,
        UUID tenantId,
        UUID connectionId,
        String connectionRef,
        PaymentProvider provider,
        PaymentMode mode,
        String externalAccountId,
        String providerEventId,
        String eventType,
        String providerOrderId,
        String providerPaymentId,
        String payloadHash,
        String encryptedPayload,
        String encryptionKeyId,
        long signatureVerifiedVersion,
        WebhookEventStatus status,
        boolean conflictDetected,
        int conflictCount,
        int attempts,
        int maxAttempts,
        Instant nextRetryAt,
        String leaseOwner,
        long leaseGeneration,
        Instant leaseUntil,
        Instant receivedAt,
        Instant processedAt,
        String lastError,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public WebhookEvent {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(receivedAt, "receivedAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (signatureVerifiedVersion < 1 || maxAttempts < 1 || version < 1 || attempts < 0 || conflictCount < 0) {
            throw new IllegalArgumentException("WebhookEvent numeric invariants violated");
        }
    }

    /**
     * Minimal sanitized projection stored envelope-encrypted in {@code webhook_events.encrypted_payload};
     * never retains PAN/CVV, card tokens, or extraneous customer PII.
     */
    public record SanitizedPayload(
            String providerEventId,
            String eventType,
            String accountId,
            String providerOrderId,
            String providerPaymentId,
            String paymentStatus,
            Boolean paymentCaptured,
            Long amountPaise,
            String currency,
            String orderStatus,
            String providerRefundId,
            String refundStatus,
            String refundReceipt,
            String refundSpeedRequested,
            String refundSpeedProcessed,
            String safeErrorCode,
            String safeErrorDescription,
            Long eventCreatedAtEpochSeconds) {}
}
