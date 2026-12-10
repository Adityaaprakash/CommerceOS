package com.commerceos.orders.domain;

/** Independent lifecycle for a request to cancel pre-dispatch order quantities. */
public enum CancellationRequestStatus {
    AUTO_APPROVED,
    PENDING_REVIEW,
    APPROVED,
    REJECTED,
    APPLIED,
    RECOVERY_REQUIRED;

    public boolean isTerminal() {
        return this == REJECTED || this == APPLIED || this == RECOVERY_REQUIRED;
    }
}
