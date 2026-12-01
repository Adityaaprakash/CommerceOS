package com.commerceos.catalog.domain;

import com.commerceos.shared.error.FieldViolation;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deterministic normalization and validation helpers for domain-neutral catalog strings,
 * product slugs, size-guide codes, HSN strings, and ISO 3166-1 alpha-2 country codes.
 */
public final class CatalogInputPolicy {

    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_SIZE_GUIDE_TITLE_LENGTH = 160;
    public static final int MAX_DESCRIPTION_LENGTH = 10_000;
    public static final int MAX_FIT_NOTES_LENGTH = 1_000;
    public static final int MIN_SLUG_LENGTH = 2;
    public static final int MAX_SLUG_LENGTH = 160;
    public static final int MIN_CODE_LENGTH = 2;
    public static final int MAX_CODE_LENGTH = 64;

    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9]+(?:-[a-z0-9]+)*$");
    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])$");
    private static final Pattern COLUMN_KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,39}$");
    private static final Pattern HSN_PATTERN = Pattern.compile("^[0-9]{4}([0-9]{2}([0-9]{2})?)?$");
    private static final Set<String> ISO_COUNTRIES = Set.of(Locale.getISOCountries());

    private CatalogInputPolicy() {}

    public static String normalizeSingleLineText(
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
        String normalized = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC);
        if (normalized.isEmpty()) {
            if (required) {
                violations.add(new FieldViolation(pointer, label + " must not be blank.", "REQUIRED"));
            }
            return null;
        }
        if (normalized.length() > maxLength) {
            violations.add(new FieldViolation(
                    pointer, label + " must not exceed " + maxLength + " characters.", "MAX_LENGTH"));
            return normalized;
        }
        if (containsDisallowedControlOrBidi(normalized, false)) {
            violations.add(new FieldViolation(
                    pointer,
                    label + " contains prohibited control or bidirectional formatting characters.",
                    "INVALID_CHARACTERS"));
        }
        return normalized;
    }

    public static String normalizeMultiLineText(
            String raw, String pointer, String label, int maxLength, List<FieldViolation> violations) {
        if (raw == null) {
            return null;
        }
        String unifiedNewlines = raw.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (unifiedNewlines.isEmpty()) {
            return null;
        }
        String normalized = Normalizer.normalize(unifiedNewlines, Normalizer.Form.NFC);
        if (normalized.length() > maxLength) {
            violations.add(new FieldViolation(
                    pointer, label + " must not exceed " + maxLength + " characters.", "MAX_LENGTH"));
            return normalized;
        }
        if (containsDisallowedControlOrBidi(normalized, true)) {
            violations.add(new FieldViolation(
                    pointer,
                    label + " contains prohibited control or bidirectional formatting characters.",
                    "INVALID_CHARACTERS"));
        }
        return normalized;
    }

    public static String normalizeSlug(String raw, String pointer, List<FieldViolation> violations) {
        return normalizeSlug(raw, pointer, "Product slug", violations);
    }

    public static String normalizeSlug(String raw, String pointer, String label, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            violations.add(new FieldViolation(pointer, label + " is required.", "REQUIRED"));
            return null;
        }
        String candidate = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        if (candidate.length() < MIN_SLUG_LENGTH || candidate.length() > MAX_SLUG_LENGTH) {
            violations.add(new FieldViolation(
                    pointer,
                    label + " must be between " + MIN_SLUG_LENGTH + " and " + MAX_SLUG_LENGTH + " characters.",
                    "INVALID_LENGTH"));
            return candidate;
        }
        if (!SLUG_PATTERN.matcher(candidate).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    label + " must contain only lowercase ASCII letters, digits, and single hyphen separators.",
                    "INVALID_SLUG"));
        }
        return candidate;
    }

    public static String normalizeCode(String raw, String pointer, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            violations.add(new FieldViolation(pointer, "Size guide code is required.", "REQUIRED"));
            return null;
        }
        String candidate = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        if (candidate.length() < MIN_CODE_LENGTH || candidate.length() > MAX_CODE_LENGTH) {
            violations.add(new FieldViolation(
                    pointer,
                    "Size guide code must be between " + MIN_CODE_LENGTH + " and " + MAX_CODE_LENGTH + " characters.",
                    "INVALID_LENGTH"));
            return candidate;
        }
        if (!CODE_PATTERN.matcher(candidate).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    "Size guide code must start/end with alphanumeric characters and use only lowercase letters, digits, '-' or '_'.",
                    "INVALID_CODE"));
        }
        return candidate;
    }

    public static String normalizeColumnKey(String raw, String pointer, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            violations.add(new FieldViolation(pointer, "Column key is required.", "REQUIRED"));
            return null;
        }
        String candidate = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        if (!COLUMN_KEY_PATTERN.matcher(candidate).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    "Column key must be 1 to 40 lowercase ASCII alphanumeric, '-' or '_' characters starting with alphanumeric.",
                    "INVALID_COLUMN_KEY"));
        }
        return candidate;
    }

    public static String normalizeHsnCode(String raw, String pointer, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String candidate = raw.trim();
        if (!HSN_PATTERN.matcher(candidate).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    "HSN code must be a 4, 6, or 8 digit numeric string preserving leading zeros.",
                    "INVALID_HSN"));
        }
        return candidate;
    }

    public static String normalizeCountryOfOrigin(String raw, String pointer, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String candidate = raw.trim().toUpperCase(Locale.ROOT);
        if (candidate.length() != 2 || !ISO_COUNTRIES.contains(candidate)) {
            violations.add(new FieldViolation(
                    pointer, "Country of origin must be a valid ISO 3166-1 alpha-2 code.", "INVALID_COUNTRY"));
        }
        return candidate;
    }

    private static boolean containsDisallowedControlOrBidi(String text, boolean allowNewlineAndTab) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (isDisallowedControl(ch, allowNewlineAndTab) || isBidiControl(ch)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDisallowedControl(char ch, boolean allowNewlineAndTab) {
        if (ch < 0x20) {
            return !(allowNewlineAndTab && (ch == '\n' || ch == '\t'));
        }
        return ch >= 0x7F && ch <= 0x9F;
    }

    private static boolean isBidiControl(char ch) {
        return (ch >= '\u202A' && ch <= '\u202E')
                || (ch >= '\u2066' && ch <= '\u2069')
                || ch == '\u200E'
                || ch == '\u200F'
                || ch == '\u061C';
    }
}
