package com.commerceos.catalog.domain;

import com.commerceos.shared.error.FieldViolation;
import java.math.BigDecimal;
import java.util.List;

/**
 * Validated physical shipping parcel dimensions for a sellable variant.
 */
public record PackageDimensions(DimensionUnit unit, BigDecimal length, BigDecimal width, BigDecimal height) {

    public static final BigDecimal MAX_DIMENSION_VALUE = new BigDecimal("10000");
    public static final int MAX_DIMENSION_SCALE = 2;

    public static PackageDimensions normalizeAndValidate(
            PackageDimensions raw, String basePointer, List<FieldViolation> violations) {
        if (raw == null) {
            return null;
        }
        if (raw.unit() == null) {
            violations.add(new FieldViolation(basePointer + "/unit", "Dimension unit is required.", "REQUIRED"));
        }
        validateAxis(raw.length(), basePointer + "/length", "Length", violations);
        validateAxis(raw.width(), basePointer + "/width", "Width", violations);
        validateAxis(raw.height(), basePointer + "/height", "Height", violations);
        return raw;
    }

    private static void validateAxis(BigDecimal val, String pointer, String label, List<FieldViolation> violations) {
        if (val == null
                || val.scale() > MAX_DIMENSION_SCALE
                || val.compareTo(BigDecimal.ZERO) <= 0
                || val.compareTo(MAX_DIMENSION_VALUE) > 0) {
            violations.add(new FieldViolation(
                    pointer,
                    label + " must be > 0, <= " + MAX_DIMENSION_VALUE + ", with at most " + MAX_DIMENSION_SCALE
                            + " decimal places.",
                    "INVALID_DIMENSION"));
        }
    }
}
