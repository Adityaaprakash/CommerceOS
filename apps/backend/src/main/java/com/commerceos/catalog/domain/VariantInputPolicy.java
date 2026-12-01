package com.commerceos.catalog.domain;

import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Deterministic validation, normalization, and canonical signature helpers for variants, SKUs,
 * attributes, integer-paise pricing, shipping weights, and image alt text.
 */
public final class VariantInputPolicy {

    public static final int MIN_SKU_LENGTH = 2;
    public static final int MAX_SKU_LENGTH = 64;
    public static final int MIN_ATTR_CODE_LENGTH = 1;
    public static final int MAX_ATTR_CODE_LENGTH = 64;
    public static final int MAX_ATTR_LABEL_LENGTH = 120;
    public static final int MAX_ALT_TEXT_LENGTH = 300;
    public static final int MAX_WEIGHT_G = 1_000_000;
    public static final long MAX_SAFE_JS_PAISE = 9_007_199_254_740_991L;
    public static final int MAX_VARIANT_AXES = 8;
    public static final String DEFAULT_OPTION_SIGNATURE = "DEFAULT";

    private static final Pattern SKU_PATTERN = Pattern.compile("^[A-Z0-9](?:[A-Z0-9._-]{0,62}[A-Z0-9])$");
    private static final Pattern ATTR_CODE_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])?$");

    private VariantInputPolicy() {}

    public record OptionSelectionPair(UUID attributeId, UUID attributeValueId) {}

    public static String normalizeSku(String raw, String pointer, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            violations.add(new FieldViolation(pointer, "Variant SKU is required.", "REQUIRED"));
            return null;
        }
        String candidate = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC).toUpperCase(Locale.ROOT);
        if (candidate.length() < MIN_SKU_LENGTH || candidate.length() > MAX_SKU_LENGTH) {
            violations.add(new FieldViolation(
                    pointer,
                    "SKU must be between " + MIN_SKU_LENGTH + " and " + MAX_SKU_LENGTH + " characters.",
                    "INVALID_LENGTH"));
            return candidate;
        }
        if (!SKU_PATTERN.matcher(candidate).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    "SKU must contain only uppercase ASCII letters, digits, '.', '-', or '_' starting/ending alphanumeric.",
                    "INVALID_SKU"));
        }
        return candidate;
    }

    public static String normalizeAttributeOrValueCode(
            String raw, String pointer, String label, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            violations.add(new FieldViolation(pointer, label + " code is required.", "REQUIRED"));
            return null;
        }
        String candidate = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        if (candidate.length() < MIN_ATTR_CODE_LENGTH || candidate.length() > MAX_ATTR_CODE_LENGTH) {
            violations.add(new FieldViolation(
                    pointer,
                    label + " code must be between " + MIN_ATTR_CODE_LENGTH + " and " + MAX_ATTR_CODE_LENGTH
                            + " characters.",
                    "INVALID_LENGTH"));
            return candidate;
        }
        if (!ATTR_CODE_PATTERN.matcher(candidate).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    label
                            + " code must start/end alphanumeric and use only lowercase ASCII letters, digits, '-' or '_'.",
                    "INVALID_CODE"));
        }
        return candidate;
    }

    public static String validateAndNormalizeCurrency(
            String rawCurrency, String pointer, List<FieldViolation> violations) {
        if (rawCurrency == null || rawCurrency.isBlank()) {
            return Money.INR;
        }
        try {
            return Money.ofMinor(0L, rawCurrency).currency();
        } catch (IllegalArgumentException ex) {
            violations.add(new FieldViolation(pointer, ex.getMessage(), "UNSUPPORTED_CURRENCY"));
            return null;
        }
    }

    public static void validatePricing(
            Long pricePaise,
            Long compareAtPaise,
            String pricePointer,
            String comparePointer,
            List<FieldViolation> violations) {
        if (pricePaise == null) {
            violations.add(new FieldViolation(pricePointer, "Variant price in paise is required.", "REQUIRED"));
            return;
        }
        if (pricePaise < 0L || pricePaise > MAX_SAFE_JS_PAISE) {
            violations.add(new FieldViolation(
                    pricePointer,
                    "Variant price must be between 0 and " + MAX_SAFE_JS_PAISE + " paise.",
                    "INVALID_PRICE"));
            return;
        }
        Money.inr(pricePaise).requireNonNegative("pricePaise");
        if (compareAtPaise != null) {
            if (compareAtPaise < 0L || compareAtPaise > MAX_SAFE_JS_PAISE) {
                violations.add(new FieldViolation(
                        comparePointer,
                        "Compare-at price must be between 0 and " + MAX_SAFE_JS_PAISE + " paise.",
                        "INVALID_COMPARE_AT_PRICE"));
            } else if (compareAtPaise < pricePaise) {
                violations.add(new FieldViolation(
                        comparePointer,
                        "Compare-at price must be greater than or equal to selling price.",
                        "COMPARE_AT_BELOW_PRICE"));
            }
        }
    }

    public static void validateWeightG(Integer weightG, String pointer, List<FieldViolation> violations) {
        if (weightG == null) {
            violations.add(new FieldViolation(pointer, "Variant weight in grams is required.", "REQUIRED"));
            return;
        }
        if (weightG < 1 || weightG > MAX_WEIGHT_G) {
            violations.add(new FieldViolation(
                    pointer, "Weight in grams must be between 1 and " + MAX_WEIGHT_G + ".", "INVALID_WEIGHT"));
        }
    }

    public static String computeCanonicalOptionSignature(
            List<OptionSelectionPair> selections, String basePointer, List<FieldViolation> violations) {
        if (selections == null || selections.isEmpty()) {
            return DEFAULT_OPTION_SIGNATURE;
        }
        if (selections.size() > MAX_VARIANT_AXES) {
            violations.add(new FieldViolation(
                    basePointer,
                    "At most " + MAX_VARIANT_AXES + " option axes may be assigned per variant.",
                    "MAX_ITEMS"));
            return DEFAULT_OPTION_SIGNATURE;
        }
        Set<UUID> seenAttrs = new LinkedHashSet<>();
        Set<UUID> seenVals = new LinkedHashSet<>();
        for (int i = 0; i < selections.size(); i++) {
            OptionSelectionPair pair = selections.get(i);
            String ptr = basePointer + "/" + i;
            if (pair == null || pair.attributeId() == null || pair.attributeValueId() == null) {
                violations.add(
                        new FieldViolation(ptr, "Both attributeId and attributeValueId are required.", "REQUIRED"));
                continue;
            }
            if (!seenAttrs.add(pair.attributeId())) {
                violations.add(new FieldViolation(
                        ptr + "/attributeId",
                        "Duplicate option axis selection for attribute " + pair.attributeId() + ".",
                        "DUPLICATE_VARIANT_AXIS"));
            }
            if (!seenVals.add(pair.attributeValueId())) {
                violations.add(new FieldViolation(
                        ptr + "/attributeValueId",
                        "Duplicate attributeValueId " + pair.attributeValueId() + ".",
                        "DUPLICATE_OPTION_VALUE"));
            }
        }
        if (!violations.isEmpty()) {
            return DEFAULT_OPTION_SIGNATURE;
        }
        return selections.stream()
                .sorted(Comparator.comparing(pair -> pair.attributeId().toString()))
                .map(pair -> "attr=" + pair.attributeId() + ":val=" + pair.attributeValueId())
                .reduce((a, b) -> a + ";" + b)
                .orElse(DEFAULT_OPTION_SIGNATURE);
    }
}
