package com.commerceos.orders.domain;

import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import java.util.Objects;

/** Regulatory document header type aligned with merchant GST registration mode (BR-MONEY-02). */
public enum InvoiceDocumentKind {
    TAX_INVOICE("TAX INVOICE"),
    BILL_OF_SUPPLY("BILL OF SUPPLY"),
    COMPOSITION_BILL_OF_SUPPLY("BILL OF SUPPLY (COMPOSITION)"),
    CREDIT_NOTE("CREDIT NOTE");

    private final String title;

    InvoiceDocumentKind(String title) {
        this.title = title;
    }

    public String title() {
        return title;
    }

    public static InvoiceDocumentKind forInvoice(GstRegistrationType registrationType) {
        Objects.requireNonNull(registrationType, "registrationType must not be null");
        return switch (registrationType) {
            case REGULAR -> TAX_INVOICE;
            case UNREGISTERED -> BILL_OF_SUPPLY;
            case COMPOSITION -> COMPOSITION_BILL_OF_SUPPLY;
        };
    }
}
