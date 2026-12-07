package com.commerceos.payments.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Payment attempt lifecycle states aligned with {@code DATABASE_DESIGN.md} and {@code BUSINESS_RULES.md}.
 * Distinct from commercial {@code OrderStatus}.
 */
public enum PaymentAttemptState {
    CREATED,
    INITIATING,
    PENDING,
    AUTHORIZED,
    CAPTURED,
    FAILED,
    EXPIRED;

    private static final Map<PaymentAttemptState, Set<PaymentAttemptState>> ALLOWED_TRANSITIONS = buildTransitions();

    private static Map<PaymentAttemptState, Set<PaymentAttemptState>> buildTransitions() {
        Map<PaymentAttemptState, Set<PaymentAttemptState>> map = new EnumMap<>(PaymentAttemptState.class);
        map.put(CREATED, EnumSet.of(INITIATING, FAILED, EXPIRED));
        map.put(INITIATING, EnumSet.of(PENDING, FAILED, EXPIRED));
        map.put(PENDING, EnumSet.of(AUTHORIZED, CAPTURED, FAILED, EXPIRED));
        map.put(AUTHORIZED, EnumSet.of(CAPTURED, FAILED, EXPIRED));
        map.put(CAPTURED, EnumSet.noneOf(PaymentAttemptState.class));
        map.put(FAILED, EnumSet.noneOf(PaymentAttemptState.class));
        map.put(EXPIRED, EnumSet.noneOf(PaymentAttemptState.class));
        return Map.copyOf(map);
    }

    public boolean canTransitionTo(PaymentAttemptState target) {
        return target != null
                && ALLOWED_TRANSITIONS.getOrDefault(this, Set.of()).contains(target);
    }

    public boolean isRetryBlocking() {
        return this == CREATED || this == INITIATING || this == PENDING || this == AUTHORIZED || this == CAPTURED;
    }

    public boolean isPayableThroughCheckout() {
        return this == PENDING || this == AUTHORIZED || this == CAPTURED;
    }
}
