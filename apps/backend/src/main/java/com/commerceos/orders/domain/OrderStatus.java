package com.commerceos.orders.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Commercial order lifecycle statuses governed by {@code BUSINESS_RULES.md} BR-ORDER.
 * Payment attempt state, COD collection state, and shipment state remain orthogonal.
 */
public enum OrderStatus {
    PENDING_PAYMENT,
    CONFIRMED,
    PROCESSING,
    COMPLETED,
    CANCELLED,
    EXPIRED,
    RTO_RETURNED;

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = buildTransitions();

    private static Map<OrderStatus, Set<OrderStatus>> buildTransitions() {
        Map<OrderStatus, Set<OrderStatus>> map = new EnumMap<>(OrderStatus.class);
        map.put(PENDING_PAYMENT, EnumSet.of(CONFIRMED, EXPIRED, CANCELLED));
        map.put(CONFIRMED, EnumSet.of(PROCESSING, CANCELLED));
        map.put(PROCESSING, EnumSet.of(COMPLETED, CANCELLED, RTO_RETURNED));
        // ADR-011 / BR-INV-05 late-capture recovery restores EXPIRED prepaid order to CONFIRMED.
        map.put(EXPIRED, EnumSet.of(CONFIRMED));
        map.put(COMPLETED, EnumSet.noneOf(OrderStatus.class));
        map.put(CANCELLED, EnumSet.noneOf(OrderStatus.class));
        map.put(RTO_RETURNED, EnumSet.noneOf(OrderStatus.class));
        return Map.copyOf(map);
    }

    public boolean canTransitionTo(OrderStatus target) {
        return target != null
                && ALLOWED_TRANSITIONS.getOrDefault(this, Set.of()).contains(target);
    }

    public boolean isTerminalWithoutRecovery() {
        return this == COMPLETED || this == CANCELLED || this == RTO_RETURNED;
    }
}
