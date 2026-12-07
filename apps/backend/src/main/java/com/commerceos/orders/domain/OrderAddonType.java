package com.commerceos.orders.domain;

/** Purchase-time add-on type preserved on immutable {@code order_item_addons} snapshots. */
public enum OrderAddonType {
    TEXT,
    NUMBER,
    OPTION_COMPONENT
}
