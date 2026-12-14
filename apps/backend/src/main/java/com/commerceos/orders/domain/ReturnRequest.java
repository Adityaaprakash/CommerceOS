package com.commerceos.orders.domain;

import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Tenant-scoped immutable request evidence plus its reviewed lifecycle projection. */
public record ReturnRequest(
        UUID id,
        UUID tenantId,
        UUID orderId,
        ActorType requesterType,
        String requesterId,
        ReturnReason reason,
        ReturnResolution requestedResolution,
        ReturnRequestStatus status,
        String policySnapshotJson,
        String reviewReason,
        String reviewedBy,
        Instant reviewedAt,
        String receivedBy,
        Instant receivedAt,
        String resolutionReference,
        String idempotencyReference,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public ReturnRequest {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(requesterType, "requesterType must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
        Objects.requireNonNull(requestedResolution, "requestedResolution must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (requesterId == null
                || requesterId.isBlank()
                || policySnapshotJson == null
                || policySnapshotJson.isBlank()) {
            throw new IllegalArgumentException("Return requester and policy snapshot are required");
        }
        if (version < 1L) {
            throw new IllegalArgumentException("version must be positive");
        }
    }
}
