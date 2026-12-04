package com.commerceos.tenancy.application;

import com.commerceos.shared.error.FieldViolation;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Syntactic and mod-36 check-digit validator for 15-character Indian GSTIN identifiers.
 * Format validation does not verify active government GST registration status.
 */
public final class GstinValidator {

    private static final Pattern GSTIN_PATTERN =
            Pattern.compile("^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z]{1}[1-9A-Z]{1}Z[0-9A-Z]{1}$");
    private static final String MOD36_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    private GstinValidator() {}

    public static String normalizeAndValidate(String rawGstin, String pointer, List<FieldViolation> violations) {
        if (rawGstin == null || rawGstin.isBlank()) {
            violations.add(new FieldViolation(pointer, "GSTIN is required.", "REQUIRED"));
            return null;
        }
        String normalized =
                Normalizer.normalize(rawGstin.trim(), Normalizer.Form.NFC).toUpperCase(Locale.ROOT);
        if (!GSTIN_PATTERN.matcher(normalized).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    "GSTIN must be a valid 15-character uppercase Indian GST identification number.",
                    "INVALID_GSTIN"));
            return normalized;
        }
        String statePrefix = normalized.substring(0, 2);
        IndiaStateCode state = IndiaStateCode.resolveGstCode(statePrefix).orElse(null);
        if (state == null || state.isOtherTerritory()) {
            violations.add(new FieldViolation(
                    pointer,
                    "GSTIN state code prefix '" + statePrefix + "' is not a supported India state/UT GST code.",
                    "INVALID_GSTIN_STATE"));
            return normalized;
        }
        char expectedCheck = computeCheckDigit(normalized.substring(0, 14));
        if (normalized.charAt(14) != expectedCheck) {
            violations.add(new FieldViolation(pointer, "GSTIN check digit is invalid.", "INVALID_GSTIN_CHECKSUM"));
        }
        return normalized;
    }

    public static char computeCheckDigit(String fourteenCharPrefix) {
        if (fourteenCharPrefix == null || fourteenCharPrefix.length() != 14) {
            throw new IllegalArgumentException("GSTIN prefix must be exactly 14 characters");
        }
        int sum = 0;
        for (int i = 0; i < 14; i++) {
            char ch = fourteenCharPrefix.charAt(i);
            int codePoint = MOD36_ALPHABET.indexOf(ch);
            if (codePoint < 0) {
                throw new IllegalArgumentException("Invalid character in GSTIN prefix: " + ch);
            }
            int factor = (i % 2 == 0) ? 1 : 2;
            int product = codePoint * factor;
            int digitSum = (product / 36) + (product % 36);
            sum += digitSum;
        }
        int checkCodePoint = (36 - (sum % 36)) % 36;
        return MOD36_ALPHABET.charAt(checkCodePoint);
    }

    public static String maskGstin(String gstin) {
        if (gstin == null || gstin.isBlank()) {
            return null;
        }
        String trimmed = gstin.trim();
        if (trimmed.length() < 6) {
            return "[MASKED]";
        }
        return trimmed.substring(0, 2) + "**********" + trimmed.substring(trimmed.length() - 3);
    }
}
