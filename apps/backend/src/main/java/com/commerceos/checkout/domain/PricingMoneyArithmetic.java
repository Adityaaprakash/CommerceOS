package com.commerceos.checkout.domain;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Objects;

/**
 * Exact checked integer-paise and {@link BigDecimal} {@link RoundingMode#HALF_UP} monetary arithmetic
 * enforcing JS-safe integer bounds ({@code 0 <= amount <= 2^53 - 1}) per API_STANDARDS and BR-MONEY-01.
 */
public final class PricingMoneyArithmetic {

    public static final long MAX_SAFE_PAISE = 9_007_199_254_740_991L;
    private static final BigDecimal BPS_DENOMINATOR = BigDecimal.valueOf(10_000L);
    private static final BigDecimal TWO = BigDecimal.valueOf(2L);

    private PricingMoneyArithmetic() {}

    public static long requireSafeNonNegative(long amountPaise, String pointer) {
        if (amountPaise < 0L || amountPaise > MAX_SAFE_PAISE) {
            throw CommerceOsException.validationFailed(
                    "Monetary amount is outside supported non-negative integer paise bounds.",
                    List.of(new FieldViolation(pointer, "Monetary amount out of bounds.", "MONETARY_OUT_OF_BOUNDS")));
        }
        return amountPaise;
    }

    public static Money requireInr(Money money, String pointer) {
        Objects.requireNonNull(money, "money must not be null");
        if (!Money.INR.equals(money.currency())) {
            throw CommerceOsException.validationFailed(
                    "Only INR currency is supported in v1.",
                    List.of(new FieldViolation(pointer, "Unsupported currency.", "UNSUPPORTED_CURRENCY")));
        }
        requireSafeNonNegative(money.amountMinor(), pointer);
        return money;
    }

    public static long checkedAdd(long leftPaise, long rightPaise, String pointer) {
        try {
            long sum = Math.addExact(leftPaise, rightPaise);
            return requireSafeNonNegative(sum, pointer);
        } catch (ArithmeticException ex) {
            throw CommerceOsException.validationFailed(
                    "Monetary addition overflow.",
                    List.of(new FieldViolation(pointer, "Monetary calculation overflow.", "MONETARY_OVERFLOW")));
        }
    }

    public static long checkedSubtract(long leftPaise, long rightPaise, String pointer) {
        try {
            long diff = Math.subtractExact(leftPaise, rightPaise);
            return requireSafeNonNegative(diff, pointer);
        } catch (ArithmeticException ex) {
            throw CommerceOsException.validationFailed(
                    "Monetary subtraction overflow.",
                    List.of(new FieldViolation(pointer, "Monetary calculation overflow.", "MONETARY_OVERFLOW")));
        }
    }

    public static long checkedMultiply(long unitPaise, int quantity, String pointer) {
        requireSafeNonNegative(unitPaise, pointer);
        if (quantity < 0) {
            throw CommerceOsException.validationFailed(
                    "Quantity must not be negative.",
                    List.of(new FieldViolation(pointer, "Quantity must not be negative.", "INVALID_QUANTITY")));
        }
        try {
            long product = Math.multiplyExact(unitPaise, (long) quantity);
            return requireSafeNonNegative(product, pointer);
        } catch (ArithmeticException ex) {
            throw CommerceOsException.validationFailed(
                    "Monetary multiplication overflow.",
                    List.of(new FieldViolation(pointer, "Monetary calculation overflow.", "MONETARY_OVERFLOW")));
        }
    }

    /**
     * Tax-exclusive GST calculation: {@code round_HALF_UP(taxablePaise * gstRateBps / 10000)}.
     */
    public static long computeExclusiveTaxPaise(long taxablePaise, int gstRateBps) {
        requireSafeNonNegative(taxablePaise, "/taxableAmount");
        if (gstRateBps < 0 || gstRateBps > TaxRuleInputPolicy.MAX_RATE_BPS) {
            throw new IllegalArgumentException("gstRateBps out of bounds: " + gstRateBps);
        }
        if (taxablePaise == 0L || gstRateBps == 0) {
            return 0L;
        }
        long tax = BigDecimal.valueOf(taxablePaise)
                .multiply(BigDecimal.valueOf(gstRateBps))
                .divide(BPS_DENOMINATOR, 0, RoundingMode.HALF_UP)
                .longValueExact();
        return requireSafeNonNegative(tax, "/taxAmount");
    }

    /**
     * Tax-inclusive taxable value extraction:
     * {@code round_HALF_UP((inclusivePaise * 10000) / (10000 + gstRateBps))}.
     * Caller computes {@code tax = inclusivePaise - taxable} so {@code taxable + tax == inclusivePaise} exactly.
     */
    public static long extractInclusiveTaxablePaise(long inclusivePaise, int gstRateBps) {
        requireSafeNonNegative(inclusivePaise, "/inclusiveAmount");
        if (gstRateBps < 0 || gstRateBps > TaxRuleInputPolicy.MAX_RATE_BPS) {
            throw new IllegalArgumentException("gstRateBps out of bounds: " + gstRateBps);
        }
        if (inclusivePaise == 0L || gstRateBps == 0) {
            return inclusivePaise;
        }
        long taxable = BigDecimal.valueOf(inclusivePaise)
                .multiply(BPS_DENOMINATOR)
                .divide(BigDecimal.valueOf(10_000L + gstRateBps), 0, RoundingMode.HALF_UP)
                .longValueExact();
        return requireSafeNonNegative(taxable, "/taxableAmount");
    }

    /**
     * Splits intra-state total GST into CGST and SGST/UTGST using {@link RoundingMode#HALF_UP}
     * for CGST and exact remainder {@code totalTaxPaise - cgst} for SGST/UTGST.
     */
    public static long splitIntraStateCgstPaise(long totalTaxPaise) {
        requireSafeNonNegative(totalTaxPaise, "/totalTax");
        if (totalTaxPaise == 0L) {
            return 0L;
        }
        return BigDecimal.valueOf(totalTaxPaise)
                .divide(TWO, 0, RoundingMode.HALF_UP)
                .longValueExact();
    }
}
