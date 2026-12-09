package com.commerceos.fulfilment.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Immutable shipment line linking a positive fulfilled quantity to a single order line item. */
public record ShipmentItem(
        UUID id, UUID tenantId, UUID shipmentId, UUID orderId, UUID orderItemId, int quantity, Instant createdAt) {

    public ShipmentItem {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(orderItemId, "orderItemId must not be null");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
