package com.commerceos.orders.domain;

/** Recoverable operational lifecycle for invoice PDF artifact rendering and private storage. */
public enum InvoicePdfStatus {
    PENDING,
    READY,
    FAILED
}
