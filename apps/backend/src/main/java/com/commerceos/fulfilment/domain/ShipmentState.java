package com.commerceos.fulfilment.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Provider-neutral shipment lifecycle state machine aligned with {@code DATABASE_DESIGN.md} and
 * {@code BUSINESS_RULES.md} BR-ORDER.
 */
public enum ShipmentState {
    DRAFT,
    PACKED,
    SHIPPED,
    DELIVERED,
    DELIVERY_EXCEPTION,
    RTO,
    RETURNED_TO_ORIGIN;

    private static final Map<ShipmentState, Set<ShipmentState>> ALLOWED_TRANSITIONS = buildTransitions();

    private static Map<ShipmentState, Set<ShipmentState>> buildTransitions() {
        Map<ShipmentState, Set<ShipmentState>> map = new EnumMap<>(ShipmentState.class);
        map.put(DRAFT, EnumSet.of(PACKED));
        map.put(PACKED, EnumSet.of(SHIPPED));
        map.put(SHIPPED, EnumSet.of(DELIVERED, DELIVERY_EXCEPTION, RTO));
        map.put(DELIVERY_EXCEPTION, EnumSet.of(SHIPPED, DELIVERED, RTO));
        map.put(RTO, EnumSet.of(RETURNED_TO_ORIGIN));
        map.put(DELIVERED, EnumSet.noneOf(ShipmentState.class));
        map.put(RETURNED_TO_ORIGIN, EnumSet.noneOf(ShipmentState.class));
        return Map.copyOf(map);
    }

    public boolean canTransitionTo(ShipmentState target) {
        return target != null
                && ALLOWED_TRANSITIONS.getOrDefault(this, Set.of()).contains(target);
    }

    public boolean consumesOrderAllowance() {
        return this != RETURNED_TO_ORIGIN;
    }

    public boolean isDelivered() {
        return this == DELIVERED;
    }
}
