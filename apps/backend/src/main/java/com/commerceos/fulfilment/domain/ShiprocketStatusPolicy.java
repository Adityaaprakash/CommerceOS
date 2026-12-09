package com.commerceos.fulfilment.domain;

import java.util.Locale;
import java.util.Set;

/**
 * Pure domain mapper from Shiprocket webhook/tracking status IDs and labels to CommerceOS {@link
 * ShipmentState} transitions, enforcing monotonic non-regression and API confirmation rules for
 * critical terminal or reverse-logistics transitions.
 */
public final class ShiprocketStatusPolicy {

    private static final Set<Integer> SHIPPED_CODES = Set.of(6, 18, 23, 24, 25, 26);
    private static final Set<Integer> DELIVERED_CODES = Set.of(7, 38);
    private static final Set<Integer> EXCEPTION_CODES = Set.of(20, 21, 40, 45, 46);
    private static final Set<Integer> RTO_IN_TRANSIT_CODES = Set.of(9, 14, 16, 17, 22, 41);
    private static final Set<Integer> RTO_DELIVERED_CODES = Set.of(42);
    private static final Set<Integer> CANCELED_CODES = Set.of(8, 43);

    private ShiprocketStatusPolicy() {}

    public record MappedStatus(
            ShipmentState targetState, boolean criticalApiConfirmationRequired, boolean externalCancelled) {}

    public static MappedStatus resolveStatus(Integer statusCode, String rawStatus) {
        if (statusCode != null) {
            if (DELIVERED_CODES.contains(statusCode)) {
                return new MappedStatus(ShipmentState.DELIVERED, true, false);
            }
            if (RTO_DELIVERED_CODES.contains(statusCode)) {
                return new MappedStatus(ShipmentState.RETURNED_TO_ORIGIN, true, false);
            }
            if (RTO_IN_TRANSIT_CODES.contains(statusCode)) {
                return new MappedStatus(ShipmentState.RTO, true, false);
            }
            if (EXCEPTION_CODES.contains(statusCode)) {
                return new MappedStatus(ShipmentState.DELIVERY_EXCEPTION, false, false);
            }
            if (SHIPPED_CODES.contains(statusCode)) {
                return new MappedStatus(ShipmentState.SHIPPED, false, false);
            }
            if (CANCELED_CODES.contains(statusCode)) {
                return new MappedStatus(null, false, true);
            }
        }
        return resolveByLabel(rawStatus);
    }

    private static final java.util.List<LabelRule> LABEL_RULES = java.util.List.of(
            new LabelRule("RTO DELIVERED", new MappedStatus(ShipmentState.RETURNED_TO_ORIGIN, true, false)),
            new LabelRule("RTO", new MappedStatus(ShipmentState.RTO, true, false)),
            new LabelRule("UNDELIVERED", new MappedStatus(ShipmentState.DELIVERY_EXCEPTION, false, false)),
            new LabelRule("EXCEPTION", new MappedStatus(ShipmentState.DELIVERY_EXCEPTION, false, false)),
            new LabelRule("LOST", new MappedStatus(ShipmentState.DELIVERY_EXCEPTION, false, false)),
            new LabelRule("DAMAGED", new MappedStatus(ShipmentState.DELIVERY_EXCEPTION, false, false)),
            new LabelRule("NDR", new MappedStatus(ShipmentState.DELIVERY_EXCEPTION, false, false)),
            new LabelRule("DELIVERED", new MappedStatus(ShipmentState.DELIVERED, true, false)),
            new LabelRule("CANCEL", new MappedStatus(null, false, true)),
            new LabelRule("SHIPPED", new MappedStatus(ShipmentState.SHIPPED, false, false)),
            new LabelRule("IN TRANSIT", new MappedStatus(ShipmentState.SHIPPED, false, false)),
            new LabelRule("OUT FOR DELIVERY", new MappedStatus(ShipmentState.SHIPPED, false, false)),
            new LabelRule("PICKED UP", new MappedStatus(ShipmentState.SHIPPED, false, false)));

    private record LabelRule(String keyword, MappedStatus outcome) {}

    private static MappedStatus resolveByLabel(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) {
            return new MappedStatus(null, false, false);
        }
        String norm = rawStatus.trim().toUpperCase(Locale.ROOT);
        for (LabelRule rule : LABEL_RULES) {
            if (norm.contains(rule.keyword())) {
                return rule.outcome();
            }
        }
        return new MappedStatus(null, false, false);
    }

    /**
     * Prevents premature state jumps that would skip dispatch inventory/invoice settlement, and
     * prevents late out-of-order events from regressing terminal {@code DELIVERED} or {@code
     * RETURNED_TO_ORIGIN} shipments.
     */
    public static boolean shouldApplyTransition(ShipmentState current, ShipmentState target) {
        if (current == null || target == null || current == target) {
            return false;
        }
        if (current == ShipmentState.DELIVERED || current == ShipmentState.RETURNED_TO_ORIGIN) {
            return false;
        }
        if (current == ShipmentState.DRAFT || current == ShipmentState.PACKED) {
            return false;
        }
        return current.canTransitionTo(target);
    }
}
