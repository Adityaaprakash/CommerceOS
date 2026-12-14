package com.commerceos.orders.domain;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Sequential tenant-scoped fiscal invoice and credit-note numbers separated cleanly from commercial
 * order display numbers (ADR-009 / BR-MONEY-05).
 */
public record InvoiceNumber(String value) {

    private static final Pattern FISCAL_SERIES = Pattern.compile("^[A-Z0-9][A-Z0-9_-]{0,31}$");
    private static final Pattern NUMBER_FORMAT = Pattern.compile("^(INV|CN)-[A-Z0-9][A-Z0-9_-]{0,31}-[0-9]{5,}$");

    public InvoiceNumber {
        Objects.requireNonNull(value, "value must not be null");
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (!NUMBER_FORMAT.matcher(normalized).matches()) {
            throw new IllegalArgumentException("Invalid invoice number format: " + value);
        }
        value = normalized;
    }

    public static String normalizeFiscalSeries(String rawSeries, int fallbackYear) {
        if (fallbackYear < 2000 || fallbackYear > 9999) {
            throw new IllegalArgumentException("fallbackYear must be a 4-digit year >= 2000");
        }
        if (rawSeries != null && !rawSeries.isBlank()) {
            String candidate = rawSeries.trim().toUpperCase(Locale.ROOT);
            if (FISCAL_SERIES.matcher(candidate).matches()) {
                return candidate;
            }
        }
        return Integer.toString(fallbackYear);
    }

    public static InvoiceNumber formatInvoice(String fiscalSeries, long sequenceValue) {
        String normalizedSeries = validateSeries(fiscalSeries);
        if (sequenceValue < 1L) {
            throw new IllegalArgumentException("sequenceValue must be >= 1");
        }
        return new InvoiceNumber(String.format(Locale.ROOT, "INV-%s-%05d", normalizedSeries, sequenceValue));
    }

    public static InvoiceNumber formatCreditNote(String fiscalSeries, long sequenceValue) {
        String normalizedSeries = validateSeries(fiscalSeries);
        if (sequenceValue < 1L) {
            throw new IllegalArgumentException("sequenceValue must be >= 1");
        }
        return new InvoiceNumber(String.format(Locale.ROOT, "CN-%s-%05d", normalizedSeries, sequenceValue));
    }

    private static String validateSeries(String fiscalSeries) {
        Objects.requireNonNull(fiscalSeries, "fiscalSeries must not be null");
        String trimmed = fiscalSeries.trim().toUpperCase(Locale.ROOT);
        if (!FISCAL_SERIES.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid fiscalSeries format: " + fiscalSeries);
        }
        return trimmed;
    }
}
