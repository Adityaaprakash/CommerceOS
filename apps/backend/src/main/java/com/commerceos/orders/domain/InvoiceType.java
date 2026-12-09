package com.commerceos.orders.domain;

/** Fiscal document classification for {@code public.invoices} (ADR-009 / BR-MONEY-05). */
public enum InvoiceType {
    INVOICE,
    CREDIT_NOTE
}
