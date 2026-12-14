package com.commerceos.orders.domain;

/** Customer preference only; no refund or exchange execution is performed by Phase 7C.2. */
public enum ReturnResolution {
    REFUND,
    EXCHANGE
}
