package com.commerceos.inventory.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable domain representation of a single tenant-scoped inventory reservation line.
 */
public record StockReservation(
        UUID id,
        UUID tenantId,
        UUID reservationId,
        UUID orderId,
        UUID orderItemId,
        UUID orderItemAddonId,
        UUID inventoryId,
        int quantity,
        ReservationStatus status,
        Instant expiresAt,
        String operationKey,
        Instant createdAt,
        Instant updatedAt) {

    public StockReservation {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        Objects.requireNonNull(inventoryId, "inventoryId must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Objects.requireNonNull(operationKey, "operationKey must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be > 0");
        }
        if (orderItemAddonId != null && orderItemId == null) {
            throw new IllegalArgumentException("orderItemAddonId requires orderItemId");
        }
    }
}
