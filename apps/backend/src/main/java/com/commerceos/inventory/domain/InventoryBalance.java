package com.commerceos.inventory.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.util.List;

/**
 * Authoritative immutable stock balance value object per BR-INV-01.
 *
 * <p>{@code onHand} counts sellable physical units; {@code quarantine} counts damaged/non-sellable
 * units tracked in a separate bucket. Authoritative availability is strictly
 * {@code onHand - reserved - allocated >= 0}.
 */
public record InventoryBalance(int onHand, int reserved, int allocated, int quarantine, int threshold) {

    public InventoryBalance {
        if (onHand < 0) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock balance.",
                    List.of(new FieldViolation("/onHand", "onHand cannot be negative.", "NEGATIVE_STOCK")));
        }
        if (reserved < 0) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock balance.",
                    List.of(new FieldViolation("/reserved", "reserved cannot be negative.", "NEGATIVE_STOCK")));
        }
        if (allocated < 0) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock balance.",
                    List.of(new FieldViolation("/allocated", "allocated cannot be negative.", "NEGATIVE_STOCK")));
        }
        if (quarantine < 0) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock balance.",
                    List.of(new FieldViolation("/quarantine", "quarantine cannot be negative.", "NEGATIVE_STOCK")));
        }
        if (threshold < 0) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock threshold.",
                    List.of(new FieldViolation("/threshold", "threshold cannot be negative.", "OUT_OF_RANGE")));
        }
        long committed = addExactLong(reserved, allocated);
        if (committed > onHand) {
            throw CommerceOsException.of(
                    ApiErrorCode.STOCK_UNAVAILABLE,
                    "Committed inventory (reserved + allocated) cannot exceed on-hand sellable stock.");
        }
    }

    public static InventoryBalance zero() {
        return new InventoryBalance(0, 0, 0, 0, 0);
    }

    public int available() {
        long committed = (long) reserved + (long) allocated;
        return Math.toIntExact((long) onHand - committed);
    }

    public InventoryBalance applyDelta(StockMovementDelta delta) {
        if (delta == null) {
            throw new IllegalArgumentException("delta must not be null");
        }
        int nextOnHand = checkedAdd(onHand, delta.deltaOnHand(), "/deltaOnHand");
        int nextReserved = checkedAdd(reserved, delta.deltaReserved(), "/deltaReserved");
        int nextAllocated = checkedAdd(allocated, delta.deltaAllocated(), "/deltaAllocated");
        int nextQuarantine = checkedAdd(quarantine, delta.deltaQuarantine(), "/deltaQuarantine");
        return new InventoryBalance(nextOnHand, nextReserved, nextAllocated, nextQuarantine, threshold);
    }

    private static int checkedAdd(int base, int delta, String pointer) {
        try {
            int next = Math.addExact(base, delta);
            if (next < 0) {
                throw CommerceOsException.validationFailed(
                        "Resulting stock quantity cannot be negative.",
                        List.of(new FieldViolation(
                                pointer, "Resulting bucket balance would be negative.", "NEGATIVE_STOCK")));
            }
            return next;
        } catch (ArithmeticException ex) {
            throw CommerceOsException.validationFailed(
                    "Stock quantity arithmetic overflow.",
                    List.of(new FieldViolation(
                            pointer, "Resulting stock balance exceeds 32-bit integer bounds.", "STOCK_OVERFLOW")));
        }
    }

    private static long addExactLong(int left, int right) {
        return (long) left + (long) right;
    }
}
