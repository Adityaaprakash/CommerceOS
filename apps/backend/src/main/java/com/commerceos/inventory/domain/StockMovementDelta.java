package com.commerceos.inventory.domain;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Signed stock bucket deltas validated uniformly against {@link StockMovementType} invariants.
 */
public record StockMovementDelta(int deltaOnHand, int deltaReserved, int deltaAllocated, int deltaQuarantine) {

    private static final Map<StockMovementType, Predicate<StockMovementDelta>> TRANSITION_RULES = buildRules();

    public static StockMovementDelta zero() {
        return new StockMovementDelta(0, 0, 0, 0);
    }

    public void validateForType(StockMovementType type) {
        Objects.requireNonNull(type, "type must not be null");
        if (type != StockMovementType.INITIALIZE && isAllZero()) {
            throw invalidDelta("Non-initialization stock movement must mutate at least one stock bucket.");
        }
        Predicate<StockMovementDelta> rule = TRANSITION_RULES.get(type);
        if (rule == null || !rule.test(this)) {
            throw invalidDelta(
                    "Signed deltas do not match permitted transition for movement type " + type.name() + ".");
        }
    }

    private boolean isAllZero() {
        return deltaOnHand == 0 && deltaReserved == 0 && deltaAllocated == 0 && deltaQuarantine == 0;
    }

    private boolean isValidInit() {
        return deltaOnHand >= 0 && deltaReserved == 0 && deltaAllocated == 0 && deltaQuarantine >= 0;
    }

    private boolean isPositiveOnHandOnly() {
        return deltaOnHand > 0 && deltaReserved == 0 && deltaAllocated == 0 && deltaQuarantine == 0;
    }

    private boolean isNonZeroOnHandOnly() {
        return deltaOnHand != 0 && deltaReserved == 0 && deltaAllocated == 0 && deltaQuarantine == 0;
    }

    private boolean isDamageWriteOff() {
        return deltaOnHand <= 0
                && deltaQuarantine <= 0
                && (deltaOnHand < 0 || deltaQuarantine < 0)
                && deltaReserved == 0
                && deltaAllocated == 0;
    }

    private boolean isQuarantineTransfer() {
        return deltaOnHand != 0
                && (long) deltaOnHand + (long) deltaQuarantine == 0L
                && deltaReserved == 0
                && deltaAllocated == 0;
    }

    private boolean isReserveIncrease() {
        return deltaOnHand == 0 && deltaReserved > 0 && deltaAllocated == 0 && deltaQuarantine == 0;
    }

    private boolean isReserveDecrease() {
        return deltaOnHand == 0 && deltaReserved < 0 && deltaAllocated == 0 && deltaQuarantine == 0;
    }

    private boolean isAllocationTransfer() {
        return deltaOnHand == 0
                && deltaReserved < 0
                && (long) deltaReserved + (long) deltaAllocated == 0L
                && deltaQuarantine == 0;
    }

    private boolean isAllocationDecrease() {
        return deltaOnHand == 0 && deltaReserved == 0 && deltaAllocated < 0 && deltaQuarantine == 0;
    }

    private boolean isDispatchDelta() {
        return deltaOnHand < 0 && deltaAllocated == deltaOnHand && deltaReserved == 0 && deltaQuarantine == 0;
    }

    private boolean isPositiveQuarantineOnly() {
        return deltaOnHand == 0 && deltaReserved == 0 && deltaAllocated == 0 && deltaQuarantine > 0;
    }

    private static Map<StockMovementType, Predicate<StockMovementDelta>> buildRules() {
        EnumMap<StockMovementType, Predicate<StockMovementDelta>> rules = new EnumMap<>(StockMovementType.class);
        rules.put(StockMovementType.INITIALIZE, StockMovementDelta::isValidInit);
        rules.put(StockMovementType.RESTOCK, StockMovementDelta::isPositiveOnHandOnly);
        rules.put(StockMovementType.RETURN_RESTOCK, StockMovementDelta::isPositiveOnHandOnly);
        rules.put(StockMovementType.COUNT_CORRECTION, StockMovementDelta::isNonZeroOnHandOnly);
        rules.put(StockMovementType.DAMAGE_WRITE_OFF, StockMovementDelta::isDamageWriteOff);
        rules.put(StockMovementType.QUARANTINE_MOVE, StockMovementDelta::isQuarantineTransfer);
        rules.put(StockMovementType.RESERVE, StockMovementDelta::isReserveIncrease);
        rules.put(StockMovementType.RESERVE_RELEASE, StockMovementDelta::isReserveDecrease);
        rules.put(StockMovementType.RESERVE_EXPIRE, StockMovementDelta::isReserveDecrease);
        rules.put(StockMovementType.ALLOCATE, StockMovementDelta::isAllocationTransfer);
        rules.put(StockMovementType.ALLOCATE_RELEASE, StockMovementDelta::isAllocationDecrease);
        rules.put(StockMovementType.DISPATCH, StockMovementDelta::isDispatchDelta);
        rules.put(StockMovementType.RETURN_QUARANTINE, StockMovementDelta::isPositiveQuarantineOnly);
        return Map.copyOf(rules);
    }

    private static CommerceOsException invalidDelta(String message) {
        return CommerceOsException.validationFailed(
                "Invalid stock movement deltas.",
                List.of(new FieldViolation("/deltas", message, "INVALID_MOVEMENT_DELTA")));
    }
}
