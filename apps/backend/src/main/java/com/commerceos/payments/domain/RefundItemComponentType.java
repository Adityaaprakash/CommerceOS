package com.commerceos.payments.domain;

/** Component breakdown category stored in immutable {@code public.refund_items} rows. */
public enum RefundItemComponentType {
    ITEM,
    SHIPPING,
    COD_FEE,
    ORDER_ADJUSTMENT
}
