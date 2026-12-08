package com.commerceos.payments.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Orthogonal COD financial obligation lifecycle (BUSINESS_RULES.md BR-ORDER).
 *
 * <p>Commercial order confirmation places COD orders in {@code orders.status = CONFIRMED}
 * alongside {@code cod_collections.status = DUE}. Collection, remittance reconciliation, failure,
 * and return states evolve independently from gateway capture state machines.
 */
public enum CodCollectionStatus {
    DUE,
    COLLECTED,
    RECONCILED,
    FAILED,
    RETURNED;

    private static final Map<CodCollectionStatus, Set<CodCollectionStatus>> ALLOWED_TRANSITIONS = Map.of(
            DUE, EnumSet.of(COLLECTED, FAILED, RETURNED),
            COLLECTED, EnumSet.of(RECONCILED, RETURNED),
            RECONCILED, EnumSet.noneOf(CodCollectionStatus.class),
            FAILED, EnumSet.noneOf(CodCollectionStatus.class),
            RETURNED, EnumSet.noneOf(CodCollectionStatus.class));

    public boolean canTransitionTo(CodCollectionStatus target) {
        return target != null && ALLOWED_TRANSITIONS.get(this).contains(target);
    }

    public boolean isTerminal() {
        return this == RECONCILED || this == FAILED || this == RETURNED;
    }
}
