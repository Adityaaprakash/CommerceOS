package com.commerceos.inventory.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped inventory aggregate root tying a catalog variant ({@code variantId}) at a stock
 * location ({@code locationId}) to its authoritative {@link InventoryBalance} and low-stock episode
 * state.
 */
public record InventoryItem(
        UUID id,
        UUID tenantId,
        UUID variantId,
        UUID locationId,
        InventoryBalance balance,
        boolean lowStockAlertActive,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public InventoryItem(
            UUID id,
            UUID tenantId,
            UUID variantId,
            UUID locationId,
            InventoryBalance balance,
            long version,
            Instant createdAt,
            Instant updatedAt) {
        this(id, tenantId, variantId, locationId, balance, false, version, createdAt, updatedAt);
    }

    public InventoryItem {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        Objects.requireNonNull(locationId, "locationId must not be null");
        Objects.requireNonNull(balance, "balance must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public int available() {
        return balance.available();
    }

    public boolean isLowStock() {
        return LowStockAlertPolicy.isLowStock(balance);
    }
}
