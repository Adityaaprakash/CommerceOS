package com.commerceos.shared.money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable integer minor-unit monetary value object (paise for INR in v1 per BR-MONEY-01).
 * Unsupported or differently scaled ISO currencies are rejected explicitly rather than silently
 * scaling by 10^2. Zero floating-point arithmetic is permitted; conversions use controlled
 * BigDecimal rounding.
 */
public record Money(long amountMinor, String currency) implements Comparable<Money> {

    public static final String INR = "INR";
    private static final Pattern ISO_CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3}$");

    public Money {
        Objects.requireNonNull(currency, "currency must not be null");
        String normalized = currency.trim().toUpperCase(Locale.ROOT);
        if (!ISO_CURRENCY_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException("currency must be a 3-letter ISO-4217 code");
        }
        if (!INR.equals(normalized)) {
            throw new IllegalArgumentException(
                    "Unsupported currency in v1 (INR only): " + normalized);
        }
        currency = normalized;
    }

    public static Money ofMinor(long amountMinor, String currency) {
        return new Money(amountMinor, currency);
    }

    public static Money inr(long paise) {
        return new Money(paise, INR);
    }

    public static Money zero(String currency) {
        return new Money(0L, currency);
    }

    public static Money zeroInr() {
        return new Money(0L, INR);
    }

    /**
     * Converts a major-unit decimal (e.g. Rupees) into integer minor units (e.g. paise)
     * using RoundingMode.HALF_UP per BR-MONEY-01.
     */
    public static Money fromMajor(BigDecimal majorAmount, String currency) {
        return fromMajor(majorAmount, currency, RoundingMode.HALF_UP);
    }

    public static Money fromMajor(BigDecimal majorAmount, String currency, RoundingMode roundingMode) {
        Objects.requireNonNull(majorAmount, "majorAmount must not be null");
        Objects.requireNonNull(roundingMode, "roundingMode must not be null");
        long minor = majorAmount.movePointRight(2).setScale(0, roundingMode).longValueExact();
        return new Money(minor, currency);
    }

    public BigDecimal toMajor() {
        return BigDecimal.valueOf(amountMinor, 2);
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(amountMinor, other.amountMinor), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(amountMinor, other.amountMinor), currency);
    }

    public Money times(long multiplier) {
        return new Money(Math.multiplyExact(amountMinor, multiplier), currency);
    }

    public Money negate() {
        return new Money(Math.negateExact(amountMinor), currency);
    }

    public boolean isZero() {
        return amountMinor == 0L;
    }

    public boolean isPositive() {
        return amountMinor > 0L;
    }

    public boolean isNegative() {
        return amountMinor < 0L;
    }

    /**
     * Operation-specific non-negative guard for line/order totals while preserving
     * negative values for ledger delta and refund-adjustment accounting.
     */
    public Money requireNonNegative(String fieldName) {
        if (amountMinor < 0L) {
            throw new IllegalArgumentException(fieldName + " must not be negative");
        }
        return this;
    }

    @Override
    public int compareTo(Money other) {
        requireSameCurrency(other);
        return Long.compare(amountMinor, other.amountMinor);
    }

    private void requireSameCurrency(Money other) {
        Objects.requireNonNull(other, "other money must not be null");
        if (!currency.equals(other.currency)) {
            throw new IllegalArgumentException(
                    "Currency mismatch: expected " + currency + " but got " + other.currency);
        }
    }
}
