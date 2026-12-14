package com.commerceos.orders.domain;

/** Customer-declared reason used by the immutable return policy snapshot. */
public enum ReturnReason {
    CHANGE_OF_MIND,
    DEFECTIVE,
    DAMAGED,
    INCORRECT_ITEM,
    OTHER;

    public boolean permitsCustomizedItem() {
        return this == DEFECTIVE || this == DAMAGED || this == INCORRECT_ITEM;
    }
}
