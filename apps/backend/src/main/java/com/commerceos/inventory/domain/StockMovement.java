package com.commerceos.inventory.domain;

import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable ledger entry persisted in {@code stock_movements}. Rows cannot be updated or deleted by
 * {@code app_runtime}.
 */
public record StockMovement(
        UUID id,
        UUID tenantId,
        UUID inventoryId,
        StockMovementType type,
        StockMovementDelta delta,
        int resultingOnHand,
        int resultingReserved,
        int resultingAllocated,
        int resultingQuarantine,
        String referenceType,
        UUID referenceId,
        ActorType actorType,
        String actorId,
        String operationKey,
        String reason,
        Instant occurredAt) {

    public StockMovement {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(inventoryId, "inventoryId must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(delta, "delta must not be null");
        Objects.requireNonNull(referenceType, "referenceType must not be null");
        Objects.requireNonNull(actorType, "actorType must not be null");
        Objects.requireNonNull(actorId, "actorId must not be null");
        Objects.requireNonNull(operationKey, "operationKey must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
    }
}
