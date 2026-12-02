package com.commerceos.inventory.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Snapshot reconciliation report verifying {@code inventory_items.reserved} balances against active
 * {@code stock_reservations} commitments and group/line lifecycle consistency.
 */
public record ReservationReconciliationReport(
        UUID tenantId,
        Instant reconciledAt,
        int totalItemsChecked,
        int matchedCount,
        int mismatchCount,
        int groupConsistencyErrors,
        int reservedWithoutActiveHoldsCount,
        List<ItemReservationReconciliation> mismatches) {

    public ReservationReconciliationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(reconciledAt, "reconciledAt must not be null");
        mismatches = mismatches == null ? List.of() : List.copyOf(mismatches);
    }

    public boolean balanced() {
        return mismatchCount == 0 && groupConsistencyErrors == 0 && mismatches.isEmpty();
    }

    public record ItemReservationReconciliation(
            UUID inventoryId,
            UUID variantId,
            UUID locationId,
            int persistedReserved,
            long activeReservedSum,
            boolean unbackedReservedWithoutHolds) {}
}
