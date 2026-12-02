package com.commerceos.inventory.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Structured tenant-scoped reconciliation result comparing persisted {@code inventory_items}
 * balances against committed {@code stock_movements} delta sums.
 */
public record InventoryReconciliationReport(
        UUID tenantId,
        Instant reconciledAt,
        int totalItemsChecked,
        int matchedCount,
        int mismatchCount,
        List<ItemReconciliation> mismatches) {

    public InventoryReconciliationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(reconciledAt, "reconciledAt must not be null");
        mismatches = mismatches == null ? List.of() : List.copyOf(mismatches);
    }

    public boolean balanced() {
        return mismatchCount == 0 && mismatches.isEmpty();
    }

    public record ItemReconciliation(
            UUID inventoryId,
            UUID variantId,
            UUID locationId,
            int persistedOnHand,
            int persistedReserved,
            int persistedAllocated,
            int persistedQuarantine,
            long ledgerOnHand,
            long ledgerReserved,
            long ledgerAllocated,
            long ledgerQuarantine,
            int movementCount,
            boolean missingInitMovement) {}
}
