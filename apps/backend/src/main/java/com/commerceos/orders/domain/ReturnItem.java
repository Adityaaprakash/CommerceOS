package com.commerceos.orders.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Quantity ledger for one order line within a return request. */
public record ReturnItem(
        UUID id,
        UUID tenantId,
        UUID returnRequestId,
        UUID orderId,
        UUID orderItemId,
        UUID shipmentId,
        int requestedQty,
        int approvedQty,
        int receivedQty,
        int inspectedQty,
        int restockQty,
        int quarantineQty,
        long version,
        Instant createdAt,
        Instant updatedAt) {
    public ReturnItem {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(returnRequestId, "returnRequestId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(orderItemId, "orderItemId must not be null");
        if (requestedQty <= 0
                || approvedQty < 0
                || receivedQty < 0
                || inspectedQty < 0
                || restockQty < 0
                || quarantineQty < 0
                || approvedQty > requestedQty
                || receivedQty > approvedQty
                || inspectedQty > receivedQty
                || restockQty + quarantineQty > inspectedQty
                || version < 1L) {
            throw new IllegalArgumentException("Invalid return item quantities");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
