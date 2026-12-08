package com.commerceos.payments.domain;

/** Authoritative origin that reported customer COD cash collection. */
public enum CodCollectionSource {
    COURIER,
    MERCHANT,
    MANUAL_DELIVERY,
    SHIPROCKET_WEBHOOK
}
