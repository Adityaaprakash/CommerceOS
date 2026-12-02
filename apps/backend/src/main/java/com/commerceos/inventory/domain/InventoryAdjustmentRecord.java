package com.commerceos.inventory.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable adjustment command ledger entry persisted in {@code inventory_adjustments} for
 * canonical request-hash verification and idempotent response replay.
 */
public record InventoryAdjustmentRecord(
        UUID id,
        UUID tenantId,
        UUID inventoryId,
        UUID movementId,
        InventoryAdjustmentReason reasonCode,
        String operationKey,
        String requestHash,
        String actorId,
        long inventoryVersionAfter,
        int thresholdAfter,
        boolean lowStockAlertActive,
        boolean lowStockAlertTriggered,
        UUID lowStockEventId,
        Instant createdAt) {

    public InventoryAdjustmentRecord {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(inventoryId, "inventoryId must not be null");
        Objects.requireNonNull(movementId, "movementId must not be null");
        Objects.requireNonNull(reasonCode, "reasonCode must not be null");
        Objects.requireNonNull(operationKey, "operationKey must not be null");
        Objects.requireNonNull(requestHash, "requestHash must not be null");
        Objects.requireNonNull(actorId, "actorId must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
