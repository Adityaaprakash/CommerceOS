package com.commerceos.orders.domain;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Value object enforcing tenant-unique commercial display numbers ({@code ORD-YYYY-00001}), strictly
 * separated from fiscal GST invoice and credit note numbering (ADR-009 / BR-ORDER-04).
 */
public record OrderNumber(String value) {

    private static final Pattern FORMAT = Pattern.compile("^ORD-[0-9]{4}-[0-9]{5,}$");

    public OrderNumber {
        Objects.requireNonNull(value, "value must not be null");
        String trimmed = value.trim();
        if (!FORMAT.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid order display number format: " + value);
        }
        value = trimmed;
    }

    public static OrderNumber format(int fiscalYear, long sequenceValue) {
        if (fiscalYear < 2000 || fiscalYear > 9999) {
            throw new IllegalArgumentException("fiscalYear must be a 4-digit year >= 2000");
        }
        if (sequenceValue < 1L) {
            throw new IllegalArgumentException("sequenceValue must be >= 1");
        }
        return new OrderNumber(String.format("ORD-%04d-%05d", fiscalYear, sequenceValue));
    }

    public static boolean isValid(String raw) {
        return raw != null && FORMAT.matcher(raw.trim()).matches();
    }
}
