package com.commerceos.fulfilment.domain;

import java.time.Instant;
import java.util.UUID;

/** Persistent tenant-scoped shipping webhook inbox row and sanitized event payload record. */
public record ShippingWebhookEvent(
        UUID id,
        UUID tenantId,
        UUID connectionId,
        String connectionRef,
        ShippingProvider provider,
        ShippingMode mode,
        String dedupKey,
        String eventType,
        String providerOrderId,
        String providerShipmentId,
        String awbCode,
        Integer providerStatusCode,
        String payloadHash,
        String encryptedPayload,
        String encryptionKeyId,
        long signatureVerifiedVersion,
        ShippingWebhookEventStatus status,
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

    public record SanitizedShippingPayload(
            String dedupKey,
            String eventType,
            String providerOrderId,
            String providerShipmentId,
            String awbCode,
            String courierName,
            Integer statusCode,
            String rawStatus,
            String activitySummary,
            String occurredAtRaw,
            boolean cancellationSignal) {}
}
