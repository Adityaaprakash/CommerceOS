package com.commerceos.orders.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Tenant-scoped finalized return-item resolution entitlement. */
public record ReturnResolutionObligation(
        UUID id,
        UUID tenantId,
        UUID returnRequestId,
        UUID returnItemId,
        UUID orderId,
        UUID orderItemId,
        ReturnResolution requestedResolution,
        ReturnResolutionObligationStatus status,
        String operationKey,
        String resolutionSnapshotJson,
        UUID resolvedReferenceId,
        Instant resolvedAt,
        Instant createdAt,
        Instant updatedAt) {

    public ReturnResolutionObligation {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(returnRequestId, "returnRequestId must not be null");
        Objects.requireNonNull(returnItemId, "returnItemId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(orderItemId, "orderItemId must not be null");
        Objects.requireNonNull(requestedResolution, "requestedResolution must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (operationKey == null
                || operationKey.isBlank()
                || resolutionSnapshotJson == null
                || resolutionSnapshotJson.isBlank()) {
            throw new IllegalArgumentException("operationKey and resolutionSnapshotJson are required");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
