package com.commerceos.inventory.domain;

import java.util.Objects;

/**
 * Pure episode-based low-stock state evaluation per BR-INV-06 ({@code available <= threshold}).
 * Emits a single alert on transition from non-low ({@code false}) to low ({@code true}) and
 * re-arms only when available stock rises strictly above the configured threshold.
 */
public final class LowStockAlertPolicy {

    public static final String EVENT_TYPE_LOW_STOCK = "inventory.low_stock.v1";

    private LowStockAlertPolicy() {}

    public record AlertTransition(boolean nextAlertActive, boolean triggered, boolean resolved) {}

    public static boolean isLowStock(InventoryBalance balance) {
        Objects.requireNonNull(balance, "balance must not be null");
        return balance.available() <= balance.threshold();
    }

    public static AlertTransition evaluateTransition(boolean currentlyAlertActive, InventoryBalance nextBalance) {
        boolean lowNow = isLowStock(nextBalance);
        boolean triggered = !currentlyAlertActive && lowNow;
        boolean resolved = currentlyAlertActive && !lowNow;
        return new AlertTransition(lowNow, triggered, resolved);
    }
}
