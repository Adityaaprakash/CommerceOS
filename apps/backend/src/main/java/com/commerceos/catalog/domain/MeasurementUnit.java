package com.commerceos.catalog.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Canonical measurement units supported by size guides, with deterministic decimal conversion.
 */
public enum MeasurementUnit {
    CM,
    IN;

    private static final BigDecimal CM_PER_INCH = new BigDecimal("2.54");
    private static final int CONVERSION_SCALE = 2;

    /**
     * Converts a canonical measurement value directly from {@code this} unit to {@code targetUnit}
     * without chaining intermediate conversions.
     */
    public BigDecimal convertTo(BigDecimal value, MeasurementUnit targetUnit) {
        Objects.requireNonNull(value, "value must not be null");
        Objects.requireNonNull(targetUnit, "targetUnit must not be null");
        if (this == targetUnit) {
            return value;
        }
        if (this == IN) {
            return value.multiply(CM_PER_INCH).setScale(CONVERSION_SCALE, RoundingMode.HALF_UP);
        }
        return value.divide(CM_PER_INCH, CONVERSION_SCALE, RoundingMode.HALF_UP);
    }
}
