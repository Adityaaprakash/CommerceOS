package com.commerceos.catalog.domain;

import com.commerceos.shared.error.FieldViolation;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Product-specific size-guide override replacing whole sections (unitDefault, measurements, fitNotes)
 * deterministically without fragile cell-level deep merging.
 */
public record SizeGuideOverride(MeasurementUnit unitDefault, SizeGuideMeasurements measurements, String fitNotes) {

    public record ResolvedSizeGuide(MeasurementUnit unitDefault, SizeGuideMeasurements measurements, String fitNotes) {}

    public static SizeGuideOverride normalizeAndValidate(
            SizeGuideOverride raw, boolean hasTemplate, String basePointer, List<FieldViolation> violations) {
        if (raw == null) {
            return null;
        }
        String fitNotes = CatalogInputPolicy.normalizeMultiLineText(
                raw.fitNotes(),
                basePointer + "/fitNotes",
                "Fit notes",
                CatalogInputPolicy.MAX_FIT_NOTES_LENGTH,
                violations);
        SizeGuideMeasurements measurements = raw.measurements() == null
                ? null
                : SizeGuideMeasurements.normalizeAndValidate(
                        raw.measurements(), basePointer + "/measurements", violations);

        if (raw.unitDefault() == null && measurements == null && fitNotes == null) {
            violations.add(new FieldViolation(
                    basePointer,
                    "Size guide override must specify at least one of unitDefault, measurements, or fitNotes.",
                    "EMPTY_OVERRIDE"));
            return null;
        }
        if (measurements != null && raw.unitDefault() == null) {
            violations.add(new FieldViolation(
                    basePointer + "/unitDefault",
                    "Measurement unit must be specified when supplying override measurements.",
                    "UNIT_REQUIRED_FOR_MEASUREMENTS"));
        }
        if (!hasTemplate && (raw.unitDefault() == null || measurements == null)) {
            violations.add(new FieldViolation(
                    basePointer,
                    "Standalone size guide override without a template requires both unitDefault and measurements.",
                    "INCOMPLETE_STANDALONE_OVERRIDE"));
        }
        return new SizeGuideOverride(raw.unitDefault(), measurements, fitNotes);
    }

    public static ResolvedSizeGuide resolve(SizeGuide template, SizeGuideOverride override) {
        if (template == null && override == null) {
            return null;
        }
        if (template == null) {
            return new ResolvedSizeGuide(override.unitDefault(), override.measurements(), override.fitNotes());
        }
        if (override == null) {
            return new ResolvedSizeGuide(template.unitDefault(), template.measurements(), template.fitNotes());
        }
        MeasurementUnit resolvedUnit = override.unitDefault() != null ? override.unitDefault() : template.unitDefault();
        SizeGuideMeasurements resolvedMeasurements;
        if (override.measurements() != null) {
            resolvedMeasurements = override.measurements();
        } else if (resolvedUnit != template.unitDefault()) {
            resolvedMeasurements = convertMeasurements(template.measurements(), template.unitDefault(), resolvedUnit);
        } else {
            resolvedMeasurements = template.measurements();
        }
        return new ResolvedSizeGuide(
                resolvedUnit,
                resolvedMeasurements,
                override.fitNotes() != null ? override.fitNotes() : template.fitNotes());
    }

    private static SizeGuideMeasurements convertMeasurements(
            SizeGuideMeasurements source, MeasurementUnit fromUnit, MeasurementUnit toUnit) {
        List<SizeGuideMeasurements.MeasurementRow> convertedRows = source.rows().stream()
                .map(row -> {
                    Map<String, BigDecimal> convertedValues = new LinkedHashMap<>();
                    row.values().forEach((k, v) -> convertedValues.put(k, fromUnit.convertTo(v, toUnit)));
                    return new SizeGuideMeasurements.MeasurementRow(
                            row.label(), Collections.unmodifiableMap(convertedValues));
                })
                .toList();
        return new SizeGuideMeasurements(source.columns(), Collections.unmodifiableList(convertedRows));
    }
}
