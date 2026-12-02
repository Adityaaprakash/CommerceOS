package com.commerceos.inventory.domain;

import java.util.Objects;

/**
 * Lifecycle state machine for logical and per-item stock reservations per BR-INV-03.
 */
public enum ReservationStatus {
    ACTIVE,
    ALLOCATED,
    RELEASED,
    EXPIRED;

    public boolean isTerminal() {
        return this != ACTIVE;
    }

    public boolean canTransitionTo(ReservationStatus target) {
        Objects.requireNonNull(target, "target must not be null");
        return this == ACTIVE && target != ACTIVE;
    }
}
