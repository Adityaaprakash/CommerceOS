package com.commerceos.catalog.domain;

import com.commerceos.catalog.domain.AddonValidationSchema.ComponentAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.NumberAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.TextAddonSchema;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Domain normalization, schema/constraint resolution, numeric-string verification, integer-paise
 * safety checks, and canonical configuration digest computation for catalog add-ons.
 */
public final class AddonInputPolicy {

    public static final int MAX_ADDON_LABEL_LENGTH = 120;
    public static final int MAX_ADDONS_PER_PRODUCT = 20;

    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])$");
    private static final Pattern STRICT_NUMBER_PATTERN = Pattern.compile("^[0-9]{1,2}$");
    private static final HexFormat HEX = HexFormat.of();

    private AddonInputPolicy() {}

    public record CanonicalSelectionEntry(
            UUID addonId, AddonType type, String normalizedValue, UUID componentVariantId) {}

    public static String normalizeAddonCode(String raw, String pointer, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            violations.add(new FieldViolation(pointer, "Add-on code is required.", "REQUIRED"));
            return null;
        }
        String candidate = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        if (candidate.length() < CatalogInputPolicy.MIN_CODE_LENGTH
                || candidate.length() > CatalogInputPolicy.MAX_CODE_LENGTH) {
            violations.add(new FieldViolation(
                    pointer,
                    "Add-on code must be between "
                            + CatalogInputPolicy.MIN_CODE_LENGTH
                            + " and "
                            + CatalogInputPolicy.MAX_CODE_LENGTH
                            + " characters.",
                    "INVALID_LENGTH"));
            return candidate;
        }
        if (!CODE_PATTERN.matcher(candidate).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    "Add-on code must start/end alphanumeric and use lowercase ASCII letters, digits, '-' or '_'.",
                    "INVALID_CODE"));
        }
        return candidate;
    }

    public static long validatePricePaise(Long rawPricePaise, String pointer, List<FieldViolation> violations) {
        if (rawPricePaise == null) {
            violations.add(new FieldViolation(pointer, "Add-on pricePaise is required.", "REQUIRED"));
            return 0L;
        }
        if (rawPricePaise < 0L || rawPricePaise > VariantInputPolicy.MAX_SAFE_JS_PAISE) {
            violations.add(new FieldViolation(
                    pointer,
                    "Add-on pricePaise must be between 0 and " + VariantInputPolicy.MAX_SAFE_JS_PAISE + ".",
                    "INVALID_PRICE"));
            return 0L;
        }
        return rawPricePaise;
    }

    public static Money checkedAddMonetaryUnit(long leftPaise, long rightPaise, String pointer) {
        try {
            long sum = Math.addExact(leftPaise, rightPaise);
            if (sum < 0L || sum > VariantInputPolicy.MAX_SAFE_JS_PAISE) {
                throw com.commerceos.shared.error.CommerceOsException.validationFailed(
                        "Configured unit price exceeds safe monetary bounds.",
                        List.of(new FieldViolation(
                                pointer, "Configured price exceeds safe limit.", "MONETARY_OVERFLOW")));
            }
            return Money.inr(sum);
        } catch (ArithmeticException ex) {
            throw com.commerceos.shared.error.CommerceOsException.validationFailed(
                    "Configured unit price overflow.",
                    List.of(new FieldViolation(pointer, "Monetary calculation overflow.", "MONETARY_OVERFLOW")));
        }
    }

    public static AddonValidationSchema resolveAndValidateDefinitionSchema(
            AddonType type, AddonValidationSchema candidate, String pointer, List<FieldViolation> violations) {
        if (type == null) {
            violations.add(new FieldViolation("/type", "Add-on type is required.", "REQUIRED"));
            return null;
        }
        if (candidate == null) {
            return switch (type) {
                case TEXT -> TextAddonSchema.defaults();
                case NUMBER -> NumberAddonSchema.defaults();
                case OPTION_COMPONENT -> ComponentAddonSchema.INSTANCE;
            };
        }
        if (candidate.type() != type) {
            violations.add(new FieldViolation(
                    pointer, "Validation schema type must match add-on type " + type + ".", "SCHEMA_TYPE_MISMATCH"));
            return candidate;
        }
        return switch (candidate) {
            case TextAddonSchema text -> validateTextSchema(text, pointer, violations);
            case NumberAddonSchema num -> validateNumberSchema(num, pointer, violations);
            case ComponentAddonSchema comp -> comp;
        };
    }

    public static ProductAddonConstraints validateBindingConstraints(
            AddonValidationSchema definitionSchema,
            ProductAddonConstraints candidate,
            String pointer,
            List<FieldViolation> violations) {
        if (candidate == null) {
            return ProductAddonConstraints.none();
        }
        switch (definitionSchema) {
            case TextAddonSchema text -> validateTextBindingOverrides(text, candidate, pointer, violations);
            case NumberAddonSchema num -> validateNumberBindingOverrides(num, candidate, pointer, violations);
            case ComponentAddonSchema ignored -> validateComponentBindingOverrides(candidate, pointer, violations);
        }
        return candidate;
    }

    public static TextAddonSchema resolveEffectiveTextSchema(
            TextAddonSchema base, ProductAddonConstraints constraints) {
        if (constraints == null) {
            return base;
        }
        int effectiveMax = constraints.maxGraphemesOverride() != null
                ? Math.min(base.maxGraphemes(), constraints.maxGraphemesOverride())
                : base.maxGraphemes();
        int effectiveMin = Math.min(base.minGraphemes(), effectiveMax);
        TextCharacterClass effectiveClass = constraints.characterClassOverride() != null
                        && constraints.characterClassOverride().isAtMostAsPermissiveAs(base.characterClass())
                ? constraints.characterClassOverride()
                : base.characterClass();
        return new TextAddonSchema(effectiveMin, effectiveMax, effectiveClass, base.uppercaseFold());
    }

    public static NumberAddonSchema resolveEffectiveNumberSchema(
            NumberAddonSchema base, ProductAddonConstraints constraints) {
        if (constraints == null) {
            return base;
        }
        int effectiveMin = constraints.minDigitsOverride() != null
                ? Math.max(base.minDigits(), Math.min(constraints.minDigitsOverride(), base.maxDigits()))
                : base.minDigits();
        int effectiveMax = constraints.maxDigitsOverride() != null
                ? Math.max(effectiveMin, Math.min(base.maxDigits(), constraints.maxDigitsOverride()))
                : base.maxDigits();
        return new NumberAddonSchema(effectiveMin, effectiveMax);
    }

    public static String validateNumberString(
            String rawInput, NumberAddonSchema schema, String pointer, List<FieldViolation> violations) {
        if (rawInput == null) {
            violations.add(new FieldViolation(pointer, "Numeric customization string is required.", "REQUIRED"));
            return null;
        }
        if (rawInput.isEmpty()) {
            violations.add(new FieldViolation(pointer, "Numeric customization string must not be empty.", "REQUIRED"));
            return null;
        }
        if (!STRICT_NUMBER_PATTERN.matcher(rawInput).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    "Numeric customization value must strictly match ^[0-9]{1,2}$ without spaces or decimals.",
                    "INVALID_NUMBER_STRING"));
            return rawInput;
        }
        int len = rawInput.length();
        if (len < schema.minDigits() || len > schema.maxDigits()) {
            violations.add(new FieldViolation(
                    pointer,
                    "Numeric customization value must contain between "
                            + schema.minDigits()
                            + " and "
                            + schema.maxDigits()
                            + " ASCII digits.",
                    "INVALID_DIGIT_LENGTH"));
        }
        return rawInput;
    }

    /**
     * Computes a collision-free SHA-256 hex digest over sorted normalized selections using explicit
     * length-prefixed framing. Excludes mutable display labels and live prices so configuration
     * identity depends strictly on selected add-ons, canonical normalized values, and physical
     * component variants.
     */
    public static String computeConfigurationHash(List<CanonicalSelectionEntry> sortedSelections) {
        List<CanonicalSelectionEntry> ordered = sortedSelections.stream()
                .sorted(Comparator.comparing(CanonicalSelectionEntry::addonId))
                .toList();
        StringBuilder canonical = new StringBuilder();
        canonical.append("v1|").append(ordered.size()).append('|');
        for (CanonicalSelectionEntry entry : ordered) {
            appendFrame(canonical, entry.addonId().toString());
            appendFrame(canonical, entry.type().name());
            appendFrame(canonical, entry.normalizedValue());
            appendFrame(
                    canonical,
                    entry.componentVariantId() != null
                            ? entry.componentVariantId().toString()
                            : "");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void appendFrame(StringBuilder sb, String value) {
        String safe = value == null ? "" : value;
        sb.append(safe.length()).append(':').append(safe).append('|');
    }

    private static TextAddonSchema validateTextSchema(
            TextAddonSchema schema, String pointer, List<FieldViolation> violations) {
        if (schema.maxGraphemes() < 1 || schema.maxGraphemes() > AddonValidationSchema.MAX_TEXT_GRAPHEMES) {
            violations.add(new FieldViolation(
                    pointer + "/maxGraphemes",
                    "Maximum graphemes must be between 1 and " + AddonValidationSchema.MAX_TEXT_GRAPHEMES + ".",
                    "OUT_OF_RANGE"));
        }
        if (schema.minGraphemes() < 1 || schema.minGraphemes() > schema.maxGraphemes()) {
            violations.add(new FieldViolation(
                    pointer + "/minGraphemes",
                    "Minimum graphemes must be between 1 and maxGraphemes.",
                    "OUT_OF_RANGE"));
        }
        if (schema.characterClass() == null) {
            violations.add(new FieldViolation(
                    pointer + "/characterClass", "Permitted character class is required.", "REQUIRED"));
        }
        return schema;
    }

    private static NumberAddonSchema validateNumberSchema(
            NumberAddonSchema schema, String pointer, List<FieldViolation> violations) {
        if (schema.minDigits() < 1 || schema.minDigits() > AddonValidationSchema.MAX_NUMBER_DIGITS) {
            violations.add(new FieldViolation(pointer + "/minDigits", "minDigits must be 1 or 2.", "OUT_OF_RANGE"));
        }
        if (schema.maxDigits() < schema.minDigits() || schema.maxDigits() > AddonValidationSchema.MAX_NUMBER_DIGITS) {
            violations.add(new FieldViolation(
                    pointer + "/maxDigits", "maxDigits must be between minDigits and 2.", "OUT_OF_RANGE"));
        }
        return schema;
    }

    private static void validateTextBindingOverrides(
            TextAddonSchema text, ProductAddonConstraints c, String pointer, List<FieldViolation> violations) {
        if (c.minDigitsOverride() != null || c.maxDigitsOverride() != null) {
            violations.add(new FieldViolation(
                    pointer, "Digit constraints are not valid for TEXT add-ons.", "INCOMPATIBLE_CONSTRAINT"));
        }
        if (c.maxGraphemesOverride() != null
                && (c.maxGraphemesOverride() < text.minGraphemes() || c.maxGraphemesOverride() > text.maxGraphemes())) {
            violations.add(new FieldViolation(
                    pointer + "/maxGraphemesOverride",
                    "Product maxGraphemesOverride must be within definition bounds ["
                            + text.minGraphemes()
                            + ", "
                            + text.maxGraphemes()
                            + "].",
                    "CONSTRAINT_WIDENING_FORBIDDEN"));
        }
        if (c.characterClassOverride() != null
                && !c.characterClassOverride().isAtMostAsPermissiveAs(text.characterClass())) {
            violations.add(new FieldViolation(
                    pointer + "/characterClassOverride",
                    "Product characterClassOverride cannot be broader than definition policy "
                            + text.characterClass()
                            + ".",
                    "CONSTRAINT_WIDENING_FORBIDDEN"));
        }
    }

    private static void validateNumberBindingOverrides(
            NumberAddonSchema num, ProductAddonConstraints c, String pointer, List<FieldViolation> violations) {
        if (c.maxGraphemesOverride() != null || c.characterClassOverride() != null) {
            violations.add(new FieldViolation(
                    pointer, "Text constraints are not valid for NUMBER add-ons.", "INCOMPATIBLE_CONSTRAINT"));
        }
        int minD = c.minDigitsOverride() != null ? c.minDigitsOverride() : num.minDigits();
        int maxD = c.maxDigitsOverride() != null ? c.maxDigitsOverride() : num.maxDigits();
        if (c.minDigitsOverride() != null && (minD < num.minDigits() || minD > num.maxDigits())) {
            violations.add(new FieldViolation(
                    pointer + "/minDigitsOverride",
                    "minDigitsOverride must be within definition bounds.",
                    "CONSTRAINT_WIDENING_FORBIDDEN"));
        }
        if (c.maxDigitsOverride() != null && (maxD < minD || maxD > num.maxDigits())) {
            violations.add(new FieldViolation(
                    pointer + "/maxDigitsOverride",
                    "maxDigitsOverride must be between effective minDigits and definition maxDigits.",
                    "CONSTRAINT_WIDENING_FORBIDDEN"));
        }
    }

    private static void validateComponentBindingOverrides(
            ProductAddonConstraints c, String pointer, List<FieldViolation> violations) {
        if (c.maxGraphemesOverride() != null
                || c.characterClassOverride() != null
                || c.minDigitsOverride() != null
                || c.maxDigitsOverride() != null) {
            violations.add(new FieldViolation(
                    pointer,
                    "Text or number constraints are not valid for OPTION_COMPONENT add-ons.",
                    "INCOMPATIBLE_CONSTRAINT"));
        }
    }
}
