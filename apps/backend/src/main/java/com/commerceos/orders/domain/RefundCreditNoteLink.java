package com.commerceos.orders.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable reconciliation link connecting a settled refund, an order, an original dispatch
 * invoice, and an issued credit note document under {@code public.refund_credit_note_links}.
 */
public record RefundCreditNoteLink(
        UUID id,
        UUID tenantId,
        UUID refundId,
        UUID orderId,
        UUID originalInvoiceId,
        UUID creditNoteId,
        String operationKey,
        long allocatedSubtotalPaise,
        long allocatedDiscountPaise,
        long allocatedShippingPaise,
        long allocatedShippingDiscountPaise,
        long allocatedCodFeePaise,
        long allocatedTaxablePaise,
        long allocatedTaxPaise,
        long allocatedTotalPaise,
        Instant createdAt) {

    public RefundCreditNoteLink {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(refundId, "refundId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(originalInvoiceId, "originalInvoiceId must not be null");
        Objects.requireNonNull(creditNoteId, "creditNoteId must not be null");
        if (operationKey == null || operationKey.isBlank()) {
            throw new IllegalArgumentException("operationKey must not be blank");
        }
        if (allocatedSubtotalPaise < 0L
                || allocatedDiscountPaise < 0L
                || allocatedShippingPaise < 0L
                || allocatedShippingDiscountPaise < 0L
                || allocatedCodFeePaise < 0L
                || allocatedTaxablePaise < 0L
                || allocatedTaxPaise < 0L
                || allocatedTotalPaise <= 0L) {
            throw new IllegalArgumentException("allocated link amounts must be non-negative with positive total");
        }
        if (allocatedTotalPaise != allocatedTaxablePaise + allocatedTaxPaise) {
            throw new IllegalArgumentException(
                    "allocatedTotalPaise must equal allocatedTaxablePaise + allocatedTaxPaise");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
