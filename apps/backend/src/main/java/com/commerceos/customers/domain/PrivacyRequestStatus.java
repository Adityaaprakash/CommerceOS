package com.commerceos.customers.domain;

/**
 * Lifecycle state machine for privacy requests.
 */
public enum PrivacyRequestStatus {
    REQUESTED,
    VERIFIED,
    PROCESSING,
    COMPLETED,
    REJECTED;

    public boolean isTerminal() {
        return this == COMPLETED || this == REJECTED;
    }

    public boolean canBeginProcessing() {
        return this == VERIFIED || this == REQUESTED || this == PROCESSING;
    }
}
