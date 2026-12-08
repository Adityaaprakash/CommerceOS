package com.commerceos.payments.domain;

/**
 * Classifies unresolved or conflicting external provider refund outcomes so durable workers and
 * webhooks reconcile safely before issuing any new mutation or releasing committed balances.
 */
public enum RefundOutcomeUncertainty {
    NONE,
    TIMEOUT_AMBIGUOUS,
    AMBIGUOUS_MULTIPLE_MATCHES,
    LOCAL_PERSIST_FAILED,
    RECONCILIATION_FAILED,
    CONFLICTING_TERMINAL_STATE;

    public boolean blocksNewCreation() {
        return this != NONE;
    }
}
