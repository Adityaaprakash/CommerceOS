package com.commerceos.orders.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Immutable line-item commercial and GST breakdown associated with an issued {@link Invoice}. */
public record InvoiceItem(
        UUID id,
        UUID tenantId,
        UUID invoiceId,
        UUID orderId,
        UUID orderItemId,
        int quantity,
        String skuSnapshot,
        String titleSnapshot,
        String hsnCode,
        String taxClass,
        int gstRateBps,
        long subtotalPaise,
        long discountPaise,
        long taxablePaise,
        long cgstPaise,
        long sgstPaise,
        long utgstPaise,
        long igstPaise,
        long taxPaise,
        long lineTotalPaise,
        Instant createdAt) {

    public InvoiceItem {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(invoiceId, "invoiceId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(orderItemId, "orderItemId must not be null");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive");
        }
        requireNonBlank(skuSnapshot, "skuSnapshot must not be blank");
        requireNonBlank(titleSnapshot, "titleSnapshot must not be blank");
        if (gstRateBps < 0 || gstRateBps > 10_000) {
            throw new IllegalArgumentException("gstRateBps out of range");
        }
        requireNonNegative(
                subtotalPaise,
                discountPaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                lineTotalPaise);
        validateLineTotals(
                subtotalPaise,
                discountPaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                lineTotalPaise);
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }

    private static void requireNonNegative(long... values) {
        for (long value : values) {
            if (value < 0) {
                throw new IllegalArgumentException("Invoice item monetary amounts cannot be negative");
            }
        }
    }

    private static void validateLineTotals(
            long subtotalPaise,
            long discountPaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long lineTotalPaise) {
        if (discountPaise > subtotalPaise) {
            throw new IllegalArgumentException("discountPaise cannot exceed subtotalPaise");
        }
        if (taxPaise != cgstPaise + sgstPaise + utgstPaise + igstPaise) {
            throw new IllegalArgumentException("taxPaise must equal CGST + SGST + UTGST + IGST");
        }
        if (lineTotalPaise != taxablePaise + taxPaise) {
            throw new IllegalArgumentException("lineTotalPaise must equal taxablePaise + taxPaise");
        }
    }

    private static void requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
    }
}
