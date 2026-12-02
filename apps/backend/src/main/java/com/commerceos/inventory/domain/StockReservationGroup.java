package com.commerceos.inventory.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Logical reservation header guaranteeing whole-reservation idempotency and atomic group locking.
 */
public record StockReservationGroup(
        UUID id,
        UUID tenantId,
        String operationKey,
        String requestHash,
        UUID orderId,
        ReservationStatus status,
        Instant expiresAt,
        Instant resolvedAt,
        Instant createdAt,
        Instant updatedAt) {

    public StockReservationGroup {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(operationKey, "operationKey must not be null");
        Objects.requireNonNull(requestHash, "requestHash must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
