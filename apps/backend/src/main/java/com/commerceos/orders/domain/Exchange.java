package com.commerceos.orders.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Tenant-scoped equal-price exchange linking an inspected return item to its replacement order. */
public record Exchange(
        UUID id,
        UUID tenantId,
        UUID returnRequestId,
        UUID returnItemId,
        UUID returnResolutionObligationId,
        UUID originalOrderId,
        UUID originalOrderItemId,
        UUID replacementOrderId,
        UUID sourceVariantId,
        UUID targetVariantId,
        int quantity,
        ExchangeStatus status,
        String operationKey,
        String requestHash,
        String fallbackReason,
        String requestedBy,
        Instant requestedAt,
        Instant resolvedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public Exchange {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(returnRequestId, "returnRequestId must not be null");
        Objects.requireNonNull(returnItemId, "returnItemId must not be null");
        Objects.requireNonNull(returnResolutionObligationId, "returnResolutionObligationId must not be null");
        Objects.requireNonNull(originalOrderId, "originalOrderId must not be null");
        Objects.requireNonNull(originalOrderItemId, "originalOrderItemId must not be null");
        Objects.requireNonNull(sourceVariantId, "sourceVariantId must not be null");
        Objects.requireNonNull(targetVariantId, "targetVariantId must not be null");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be > 0");
        }
        Objects.requireNonNull(status, "status must not be null");
        if (operationKey == null || operationKey.isBlank() || requestHash == null || requestHash.isBlank()) {
            throw new IllegalArgumentException("operationKey and requestHash must not be blank");
        }
        if (requestedBy == null || requestedBy.isBlank()) {
            throw new IllegalArgumentException("requestedBy must not be blank");
        }
        if ((status == ExchangeStatus.REPLACEMENT_CREATED || status == ExchangeStatus.COMPLETED)
                && replacementOrderId == null) {
            throw new IllegalArgumentException("replacementOrderId is required once replacement is created");
        }
        if (version < 1L) {
            throw new IllegalArgumentException("version must be positive");
        }
        Objects.requireNonNull(requestedAt, "requestedAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
