package com.commerceos.inventory.domain;

/**
 * Canonical ledger movement classifications recorded in immutable {@code stock_movements} rows per
 * BR-INV-01..06.
 */
public enum StockMovementType {
    INITIALIZE,
    RESTOCK,
    COUNT_CORRECTION,
    DAMAGE_WRITE_OFF,
    QUARANTINE_MOVE,
    RESERVE,
    RESERVE_RELEASE,
    RESERVE_EXPIRE,
    ALLOCATE,
    ALLOCATE_RELEASE,
    DISPATCH,
    RETURN_RESTOCK,
    RETURN_QUARANTINE
}
