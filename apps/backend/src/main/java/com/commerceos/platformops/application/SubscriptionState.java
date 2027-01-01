package com.commerceos.platformops.application;

import java.util.Set;

/**
 * Authoritative SaaS tenant subscription lifecycle states aligned with {@code BR-SAAS-01},
 * {@code V063}, and {@code V067}.
 */
public enum SubscriptionState {
    TRIALING,
    PENDING_AUTHORIZATION,
    ACTIVE,
    PAST_DUE,
    PAUSED,
    CANCELLED,
    EXPIRED;

    public static final Set<SubscriptionState> EFFECTIVE_STATES =
            Set.of(TRIALING, PENDING_AUTHORIZATION, ACTIVE, PAST_DUE, PAUSED);

    public boolean isEffective() {
        return EFFECTIVE_STATES.contains(this);
    }

    public boolean isTerminal() {
        return this == CANCELLED || this == EXPIRED;
    }

    public static SubscriptionState parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Subscription state must not be blank");
        }
        return SubscriptionState.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
    }
}
