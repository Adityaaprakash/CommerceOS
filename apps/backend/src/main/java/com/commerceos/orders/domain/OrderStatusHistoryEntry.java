package com.commerceos.orders.domain;

import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Immutable append-only audit trail entry recording commercial order state transitions. */
public record OrderStatusHistoryEntry(
        UUID id,
        UUID tenantId,
        UUID orderId,
        OrderStatus priorStatus,
        OrderStatus newStatus,
        String actor,
        ActorType actorType,
        String reason,
        Instant occurredAt,
        String correlationId) {

    public OrderStatusHistoryEntry {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(newStatus, "newStatus must not be null");
        if (actor == null || actor.isBlank()) {
            throw new IllegalArgumentException("actor must not be blank");
        }
        Objects.requireNonNull(actorType, "actorType must not be null");
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason must not be blank");
        }
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
    }
}
