package com.commerceos.payments.domain;

/**
 * Tracks whether a payment attempt carries an uncertain external provider outcome requiring
 * reconciliation rather than blind duplicate provider order creation.
 */
public enum PaymentOutcomeUncertainty {
    NONE,
    TIMEOUT_AMBIGUOUS,
    AMBIGUOUS_MULTIPLE_MATCHES,
    RECONCILIATION_FAILED,
    LOCAL_PERSIST_FAILED;

    public boolean blocksBlindRetry() {
        return this != NONE;
    }
}
