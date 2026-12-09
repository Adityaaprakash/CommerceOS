package com.commerceos.fulfilment.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable leased record governing single-writer external courier API calls and timeout-ambiguity
 * recovery without holding PostgreSQL transactions open across network I/O.
 */
public record ShippingProviderOperation(
        UUID id,
        UUID tenantId,
        UUID shipmentId,
        UUID connectionId,
        long credentialVersion,
        ShippingProvider provider,
        ShippingMode mode,
        ShippingOperationType operationType,
        String localOperationKey,
        String requestHash,
        ShippingOperationState state,
        String leaseOwner,
        long leaseGeneration,
        Instant leaseUntil,
        String providerOrderId,
        String providerShipmentId,
        String awbCode,
        int reconcileAttempts,
        String safeErrorCode,
        String safeErrorSummary,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public ShippingProviderOperation {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(operationType, "operationType must not be null");
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (localOperationKey == null || localOperationKey.isBlank()) {
            throw new IllegalArgumentException("localOperationKey must not be blank");
        }
        if (requestHash == null || requestHash.isBlank()) {
            throw new IllegalArgumentException("requestHash must not be blank");
        }
    }

    public boolean isLeaseActive(Instant now) {
        return state == ShippingOperationState.INITIATING && leaseUntil != null && leaseUntil.isAfter(now);
    }
}
