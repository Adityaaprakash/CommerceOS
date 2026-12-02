package com.commerceos.inventory.domain;

/**
 * Permitted merchant manual inventory adjustment reason codes per BR-INV-06.
 */
public enum InventoryAdjustmentReason {
    RESTOCK(StockMovementType.RESTOCK),
    COUNT_CORRECTION(StockMovementType.COUNT_CORRECTION),
    DAMAGE_WRITE_OFF(StockMovementType.DAMAGE_WRITE_OFF),
    QUARANTINE_MOVE(StockMovementType.QUARANTINE_MOVE);

    private final StockMovementType movementType;

    InventoryAdjustmentReason(StockMovementType movementType) {
        this.movementType = movementType;
    }

    public StockMovementType movementType() {
        return movementType;
    }
}
