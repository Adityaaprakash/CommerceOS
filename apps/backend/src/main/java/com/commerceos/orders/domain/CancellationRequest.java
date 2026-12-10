package com.commerceos.orders.domain;

import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Immutable projection of the tenant-scoped cancellation evidence record. */
public record CancellationRequest(
        UUID id,
        UUID tenantId,
        UUID orderId,
        ActorType requesterType,
        String requesterId,
        String reason,
        String itemsSnapshotJson,
        CancellationRequestStatus status,
        String reviewedBy,
        Instant reviewedAt,
        String reviewReason,
        Instant resolvedAt,
        String idempotencyReference,
        UUID financialRecoveryReference,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public CancellationRequest {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(requesterType, "requesterType must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (requesterId == null || requesterId.isBlank() || reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("Cancellation requester and reason are required");
        }
        if (version < 1L) {
            throw new IllegalArgumentException("version must be positive");
        }
    }
}
