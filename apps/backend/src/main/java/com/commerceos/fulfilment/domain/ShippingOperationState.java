package com.commerceos.fulfilment.domain;

/**
 * Durable execution state of a leased external shipping provider operation.
 */
public enum ShippingOperationState {
    INITIATING,
    SUCCEEDED,
    FAILED,
    TIMEOUT_AMBIGUOUS,
    RECONCILED;

    public boolean blocksBlindRetry() {
        return this == INITIATING || this == TIMEOUT_AMBIGUOUS;
    }

    public boolean blocksManualFallback() {
        return this == INITIATING || this == TIMEOUT_AMBIGUOUS;
    }
}
