package com.commerceos.catalog.domain;

import com.commerceos.shared.error.FieldViolation;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Domain-neutral tabular measurement schema for reusable size guides and product-specific overrides.
 */
public record SizeGuideMeasurements(List<MeasurementColumn> columns, List<MeasurementRow> rows) {

    public static final int MAX_COLUMNS = 20;
    public static final int MAX_ROWS = 50;
    public static final int MAX_COLUMN_LABEL_LENGTH = 80;
    public static final int MAX_ROW_LABEL_LENGTH = 60;
    public static final int MAX_MEASUREMENT_SCALE = 4;
    public static final int MAX_JSON_BYTES = 65_536;
    public static final BigDecimal MAX_MEASUREMENT_VALUE = new BigDecimal("100000");

    public record MeasurementColumn(String key, String label) {}

    public record MeasurementRow(String label, Map<String, BigDecimal> values) {}

    public static SizeGuideMeasurements normalizeAndValidate(
            SizeGuideMeasurements raw, String basePointer, List<FieldViolation> violations) {
        if (raw == null) {
            violations.add(new FieldViolation(basePointer, "Measurements table is required.", "REQUIRED"));
            return null;
        }
        if (raw.columns() == null || raw.columns().isEmpty()) {
            violations.add(new FieldViolation(
                    basePointer + "/columns", "At least one measurement column is required.", "REQUIRED"));
            return null;
        }
        if (raw.columns().size() > MAX_COLUMNS) {
            violations.add(new FieldViolation(
                    basePointer + "/columns", "Measurement columns must not exceed " + MAX_COLUMNS + ".", "MAX_ITEMS"));
            return null;
        }
        if (raw.rows() == null || raw.rows().isEmpty()) {
            violations.add(
                    new FieldViolation(basePointer + "/rows", "At least one measurement row is required.", "REQUIRED"));
            return null;
        }
        if (raw.rows().size() > MAX_ROWS) {
            violations.add(new FieldViolation(
                    basePointer + "/rows", "Measurement rows must not exceed " + MAX_ROWS + ".", "MAX_ITEMS"));
            return null;
        }

        List<MeasurementColumn> normalizedColumns = validateColumns(raw.columns(), basePointer, violations);
        Set<String> columnKeys = new LinkedHashSet<>();
        for (MeasurementColumn col : normalizedColumns) {
            if (col.key() != null) {
                columnKeys.add(col.key());
            }
        }
        List<MeasurementRow> normalizedRows = validateRows(raw.rows(), columnKeys, basePointer, violations);
        return new SizeGuideMeasurements(
                Collections.unmodifiableList(normalizedColumns), Collections.unmodifiableList(normalizedRows));
    }

    private static List<MeasurementColumn> validateColumns(
            List<MeasurementColumn> rawColumns, String basePointer, List<FieldViolation> violations) {
        List<MeasurementColumn> result = new ArrayList<>(rawColumns.size());
        Set<String> seenKeys = new LinkedHashSet<>();
        for (int i = 0; i < rawColumns.size(); i++) {
            String ptr = basePointer + "/columns/" + i;
            MeasurementColumn col = rawColumns.get(i);
            if (col == null) {
                violations.add(new FieldViolation(ptr, "Measurement column must not be null.", "REQUIRED"));
                continue;
            }
            String key = CatalogInputPolicy.normalizeColumnKey(col.key(), ptr + "/key", violations);
            if (key != null && !seenKeys.add(key)) {
                violations.add(new FieldViolation(ptr + "/key", "Duplicate column key: " + key, "DUPLICATE_COLUMN"));
            }
            String label = CatalogInputPolicy.normalizeSingleLineText(
                    col.label(), ptr + "/label", "Column label", MAX_COLUMN_LABEL_LENGTH, true, violations);
            result.add(new MeasurementColumn(key, label));
        }
        return result;
    }

    private static List<MeasurementRow> validateRows(
            List<MeasurementRow> rawRows, Set<String> columnKeys, String basePointer, List<FieldViolation> violations) {
        List<MeasurementRow> result = new ArrayList<>(rawRows.size());
        Set<String> seenNormalizedRowLabels = new LinkedHashSet<>();
        for (int i = 0; i < rawRows.size(); i++) {
            String ptr = basePointer + "/rows/" + i;
            MeasurementRow row = rawRows.get(i);
            if (row == null) {
                violations.add(new FieldViolation(ptr, "Measurement row must not be null.", "REQUIRED"));
                continue;
            }
            String label = CatalogInputPolicy.normalizeSingleLineText(
                    row.label(), ptr + "/label", "Row label", MAX_ROW_LABEL_LENGTH, true, violations);
            if (label != null && !seenNormalizedRowLabels.add(label.toLowerCase(Locale.ROOT))) {
                violations.add(
                        new FieldViolation(ptr + "/label", "Duplicate row label: " + label, "DUPLICATE_ROW_LABEL"));
            }
            Map<String, BigDecimal> normalizedValues =
                    validateRowValues(row.values(), columnKeys, ptr + "/values", violations);
            result.add(new MeasurementRow(label, normalizedValues));
        }
        return result;
    }

    private static Map<String, BigDecimal> validateRowValues(
            Map<String, BigDecimal> rawValues, Set<String> columnKeys, String ptr, List<FieldViolation> violations) {
        if (rawValues == null) {
            violations.add(new FieldViolation(ptr, "Row measurement values are required.", "REQUIRED"));
            return Map.of();
        }
        Map<String, BigDecimal> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, BigDecimal> entry : rawValues.entrySet()) {
            String normalizedKey =
                    entry.getKey() == null ? null : entry.getKey().trim().toLowerCase(Locale.ROOT);
            if (normalizedKey == null || !columnKeys.contains(normalizedKey)) {
                violations.add(new FieldViolation(
                        ptr, "Unknown measurement column key: " + entry.getKey(), "UNKNOWN_COLUMN_KEY"));
                continue;
            }
            BigDecimal val = entry.getValue();
            if (!isValidMeasurementValue(val)) {
                violations.add(new FieldViolation(
                        ptr + "/" + normalizedKey,
                        "Measurement value must be > 0, <= " + MAX_MEASUREMENT_VALUE + ", with at most "
                                + MAX_MEASUREMENT_SCALE + " decimal places.",
                        "INVALID_MEASUREMENT_VALUE"));
                continue;
            }
            normalized.put(normalizedKey, val);
        }
        for (String requiredKey : columnKeys) {
            if (!normalized.containsKey(requiredKey)) {
                violations.add(new FieldViolation(
                        ptr + "/" + requiredKey,
                        "Missing measurement value for column '" + requiredKey + "'.",
                        "MISSING_MEASUREMENT_VALUE"));
            }
        }
        return Collections.unmodifiableMap(normalized);
    }

    private static boolean isValidMeasurementValue(BigDecimal value) {
        if (value == null) {
            return false;
        }
        if (value.scale() > MAX_MEASUREMENT_SCALE || value.scale() < -6) {
            return false;
        }
        return value.compareTo(BigDecimal.ZERO) > 0 && value.compareTo(MAX_MEASUREMENT_VALUE) <= 0;
    }
}
