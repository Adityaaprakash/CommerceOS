package com.commerceos.orders.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable commercial and GST invoice record issued atomically on shipment dispatch per ADR-009.
 * Financial and identity fields remain immutable after creation; only recoverable PDF operational
 * status fields transition asynchronously.
 */
public record Invoice(
        UUID id,
        UUID tenantId,
        UUID orderId,
        UUID shipmentId,
        InvoiceType type,
        InvoiceDocumentKind documentKind,
        UUID originalInvoiceId,
        String fiscalSeries,
        String invoiceNumber,
        String currency,
        long subtotalPaise,
        long discountPaise,
        long shippingPaise,
        long shippingDiscountPaise,
        long codFeePaise,
        long taxablePaise,
        long cgstPaise,
        long sgstPaise,
        long utgstPaise,
        long igstPaise,
        long taxPaise,
        long grandTotalPaise,
        String snapshotJson,
        String issuedBy,
        Instant issuedAt,
        InvoicePdfStatus pdfStatus,
        String objectKey,
        String pdfSha256,
        Long pdfSizeBytes,
        Instant pdfGeneratedAt,
        String pdfLastError,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public Invoice {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(documentKind, "documentKind must not be null");
        Objects.requireNonNull(fiscalSeries, "fiscalSeries must not be null");
        new InvoiceNumber(invoiceNumber);
        if (!"INR".equals(currency)) {
            throw new IllegalArgumentException("currency must be INR");
        }
        requireNonNegative(
                subtotalPaise,
                discountPaise,
                shippingPaise,
                shippingDiscountPaise,
                codFeePaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise);
        validateInvoiceTotals(taxablePaise, cgstPaise, sgstPaise, utgstPaise, igstPaise, taxPaise, grandTotalPaise);
        requireNonBlank(snapshotJson, "snapshotJson must not be blank");
        requireNonBlank(issuedBy, "issuedBy must not be blank");
        Objects.requireNonNull(issuedAt, "issuedAt must not be null");
        Objects.requireNonNull(pdfStatus, "pdfStatus must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    private static void requireNonNegative(long... values) {
        for (long value : values) {
            if (value < 0) {
                throw new IllegalArgumentException("Invoice monetary fields must be non-negative");
            }
        }
    }

    private static void validateInvoiceTotals(
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise) {
        if (taxPaise != cgstPaise + sgstPaise + utgstPaise + igstPaise) {
            throw new IllegalArgumentException("taxPaise must equal CGST + SGST + UTGST + IGST");
        }
        if (grandTotalPaise != taxablePaise + taxPaise) {
            throw new IllegalArgumentException("grandTotalPaise must equal taxablePaise + taxPaise");
        }
    }

    private static void requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
    }
}
