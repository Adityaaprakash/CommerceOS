package com.commerceos.inventory.domain;

import com.commerceos.shared.error.FieldViolation;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Domain input normalization and validation rules for stock locations, Indian PIN/state codes,
 * and immutable movement ledger metadata.
 */
public final class InventoryInputPolicy {

    public static final int MAX_LOCATION_NAME = 120;
    public static final int MAX_ADDRESS_LINE = 200;
    public static final int MAX_CITY = 80;
    public static final int MAX_REASON = 300;
    public static final int MAX_OPERATION_KEY = 128;
    public static final int MAX_ACTOR_ID = 128;
    public static final int MAX_REFERENCE_TYPE = 48;

    private static final Pattern LOCATION_CODE_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])$");
    private static final Pattern INDIA_PIN_PATTERN = Pattern.compile("^[1-9][0-9]{5}$");
    private static final Set<String> VALID_INDIA_STATE_CODES = Set.of(
            "01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12", "13", "14", "15", "16", "17", "18",
            "19", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30", "31", "32", "33", "34", "35", "36",
            "37", "38", "97", "AN", "AP", "AR", "AS", "BR", "CG", "CH", "DD", "DH", "DL", "GA", "GJ", "HP", "HR", "JH",
            "JK", "KA", "KL", "LA", "LD", "MH", "ML", "MN", "MP", "MZ", "NL", "OD", "OR", "PB", "PY", "RJ", "SK", "TN",
            "TR", "TS", "UK", "UP", "UT", "WB");

    private InventoryInputPolicy() {}

    public static String normalizeLocationCode(String raw, String pointer, List<FieldViolation> violations) {
        String normalized = normalizeScalar(raw, pointer, "Location code", 64, true, violations);
        if (normalized == null) {
            return null;
        }
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.length() < 2 || !LOCATION_CODE_PATTERN.matcher(lower).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    "Location code must be 2..64 lowercase ASCII letters, digits, '-' or '_'.",
                    "INVALID_CODE"));
        }
        return lower;
    }

    public static String normalizeStateCode(String raw, String pointer, List<FieldViolation> violations) {
        String normalized = normalizeScalar(raw, pointer, "State code", 8, true, violations);
        if (normalized == null) {
            return null;
        }
        String upper = normalized.toUpperCase(Locale.ROOT);
        if (!VALID_INDIA_STATE_CODES.contains(upper)) {
            violations.add(new FieldViolation(
                    pointer,
                    "State code must be a valid India 2-letter state/UT code or 2-digit GST state code.",
                    "INVALID_STATE_CODE"));
        }
        return upper;
    }

    public static String normalizePostalCode(String raw, String pointer, List<FieldViolation> violations) {
        String normalized = normalizeScalar(raw, pointer, "Postal PIN code", 6, true, violations);
        if (normalized == null) {
            return null;
        }
        if (!INDIA_PIN_PATTERN.matcher(normalized).matches()) {
            violations.add(new FieldViolation(
                    pointer, "Postal code must be a valid 6-digit Indian PIN code.", "INVALID_POSTAL_CODE"));
        }
        return normalized;
    }

    public static String normalizeCountryCode(String raw, String pointer, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            return "IN";
        }
        String upper = normalizeScalar(raw, pointer, "Country code", 2, true, violations);
        if (upper == null) {
            return null;
        }
        String normalized = upper.toUpperCase(Locale.ROOT);
        if (!"IN".equals(normalized)) {
            violations.add(
                    new FieldViolation(pointer, "Only country code 'IN' is supported in v1.", "INVALID_COUNTRY"));
        }
        return normalized;
    }

    public static String normalizeScalar(
            String raw,
            String pointer,
            String label,
            int maxLength,
            boolean required,
            List<FieldViolation> violations) {
        if (raw == null) {
            if (required) {
                violations.add(new FieldViolation(pointer, label + " is required.", "REQUIRED"));
            }
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            if (required) {
                violations.add(new FieldViolation(pointer, label + " must not be blank.", "REQUIRED"));
            }
            return null;
        }
        String nfc = Normalizer.normalize(trimmed, Normalizer.Form.NFC);
        if (nfc.length() > maxLength) {
            violations.add(new FieldViolation(
                    pointer, label + " must not exceed " + maxLength + " characters.", "MAX_LENGTH"));
            return nfc;
        }
        if (hasProhibitedControlOrBidi(nfc)) {
            violations.add(new FieldViolation(
                    pointer,
                    label + " contains prohibited control, BiDi, or formatting characters.",
                    "INVALID_CHARACTERS"));
        }
        return nfc;
    }

    private static boolean hasProhibitedControlOrBidi(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (isDisallowedCodePoint(cp)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDisallowedCodePoint(int cp) {
        return cp <= 0x1F
                || (cp >= 0x7F && cp <= 0x9F)
                || (cp >= 0x202A && cp <= 0x202E)
                || (cp >= 0x2066 && cp <= 0x2069)
                || cp == 0x200E
                || cp == 0x200F
                || cp == 0x061C
                || Character.getType(cp) == Character.FORMAT;
    }
}
