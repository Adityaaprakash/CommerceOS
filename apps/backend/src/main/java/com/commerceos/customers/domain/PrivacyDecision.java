package com.commerceos.customers.domain;

/**
 * Recorded disposition outcome of a processed privacy request.
 */
public enum PrivacyDecision {
    APPROVED,
    FULFILLED,
    REJECTED,
    DEFERRED_DOWNSTREAM
}
