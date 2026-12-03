package com.commerceos.customers.domain;

import com.commerceos.shared.error.FieldViolation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Input normalization and validation rules for tenant-scoped customer profiles, India delivery
 * addresses, search queries, and privacy request metadata.
 */
public final class CustomerInputPolicy {

    public static final int MAX_DISPLAY_NAME = 120;
    public static final int MAX_RECIPIENT_NAME = 120;
    public static final int MAX_ADDRESS_LINE = 200;
    public static final int MAX_CITY = 80;
    public static final int MAX_OPERATION_KEY = 128;
    public static final int MAX_REASON_LENGTH = 300;
    public static final int MIN_SEARCH_QUERY = 3;
    public static final int MAX_SEARCH_QUERY = 120;
    public static final int MAX_EMAIL_LENGTH = 320;

    private static final Pattern INDIA_PIN_PATTERN = Pattern.compile("^[1-9][0-9]{5}$");
    private static final Pattern INDIA_MOBILE_PATTERN = Pattern.compile("^[6-9][0-9]{9}$");
    private static final Pattern LAST4_PHONE_PATTERN = Pattern.compile("^[0-9]{4}$");
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$");
    private static final Set<String> VALID_INDIA_STATE_CODES = Set.of(
            "01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12", "13", "14", "15", "16", "17", "18",
            "19", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30", "31", "32", "33", "34", "35", "36",
            "37", "38", "97", "AN", "AP", "AR", "AS", "BR", "CG", "CH", "DD", "DH", "DL", "GA", "GJ", "HP", "HR", "JH",
            "JK", "KA", "KL", "LA", "LD", "MH", "ML", "MN", "MP", "MZ", "NL", "OD", "OR", "PB", "PY", "RJ", "SK", "TN",
            "TR", "TS", "UK", "UP", "UT", "WB");

    private CustomerInputPolicy() {}

    public static String normalizeDisplayName(
            String raw, String pointer, boolean required, List<FieldViolation> violations) {
        return normalizeScalar(raw, pointer, "Display name", 1, MAX_DISPLAY_NAME, required, violations);
    }

    public static String normalizeRecipientName(String raw, String pointer, List<FieldViolation> violations) {
        return normalizeScalar(raw, pointer, "Recipient name", 1, MAX_RECIPIENT_NAME, true, violations);
    }

    public static String normalizeAddressLine(
            String raw, String pointer, String label, boolean required, List<FieldViolation> violations) {
        return normalizeScalar(raw, pointer, label, 1, MAX_ADDRESS_LINE, required, violations);
    }

    public static String normalizeCity(String raw, String pointer, List<FieldViolation> violations) {
        return normalizeScalar(raw, pointer, "City", 1, MAX_CITY, true, violations);
    }

    public static String normalizePhone(String raw, String pointer, boolean required, List<FieldViolation> violations) {
        String scalar = normalizeScalar(raw, pointer, "Phone number", 24, required, violations);
        if (scalar == null) {
            return null;
        }
        String digitsOnly = stripPhoneFormatting(scalar);
        String tenDigit = stripIndiaDialPrefix(digitsOnly);
        if (!INDIA_MOBILE_PATTERN.matcher(tenDigit).matches()) {
            violations.add(new FieldViolation(
                    pointer, "Phone number must be a valid 10-digit Indian mobile number.", "INVALID_PHONE"));
            return tenDigit;
        }
        return tenDigit;
    }

    public static String normalizeStateCode(String raw, String pointer, List<FieldViolation> violations) {
        String scalar = normalizeScalar(raw, pointer, "State code", 8, true, violations);
        if (scalar == null) {
            return null;
        }
        String upper = scalar.toUpperCase(Locale.ROOT);
        if (!VALID_INDIA_STATE_CODES.contains(upper)) {
            violations.add(new FieldViolation(
                    pointer,
                    "State code must be a valid India 2-letter state/UT code or 2-digit GST state code.",
                    "INVALID_STATE_CODE"));
        }
        return upper;
    }

    public static String normalizePostalCode(String raw, String pointer, List<FieldViolation> violations) {
        String scalar = normalizeScalar(raw, pointer, "Postal PIN code", 6, true, violations);
        if (scalar == null) {
            return null;
        }
        if (!INDIA_PIN_PATTERN.matcher(scalar).matches()) {
            violations.add(new FieldViolation(
                    pointer, "Postal code must be a valid 6-digit Indian PIN code.", "INVALID_POSTAL_CODE"));
        }
        return scalar;
    }

    public static String normalizeCountryCode(String raw, String pointer, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            return "IN";
        }
        String scalar = normalizeScalar(raw, pointer, "Country code", 2, true, violations);
        if (scalar == null) {
            return null;
        }
        String upper = scalar.toUpperCase(Locale.ROOT);
        if (!"IN".equals(upper)) {
            violations.add(
                    new FieldViolation(pointer, "Only country code 'IN' is supported in v1.", "INVALID_COUNTRY"));
        }
        return upper;
    }

    public static String normalizeEmailOrNull(String rawEmail, String pointer, List<FieldViolation> violations) {
        if (rawEmail == null) {
            return null;
        }
        String trimmed = Normalizer.normalize(rawEmail.trim(), Normalizer.Form.NFC);
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_EMAIL_LENGTH || hasProhibitedControlOrBidi(trimmed)) {
            violations.add(new FieldViolation(pointer, "Email format is invalid.", "INVALID_EMAIL"));
            return null;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        int at = lower.indexOf('@');
        if (at <= 0 || at > 64 || !EMAIL_PATTERN.matcher(lower).matches()) {
            violations.add(new FieldViolation(pointer, "Email format is invalid.", "INVALID_EMAIL"));
            return null;
        }
        return lower;
    }

    public static String normalizeOperationKey(String raw, String pointer, List<FieldViolation> violations) {
        return normalizeScalar(raw, pointer, "operationKey", 1, MAX_OPERATION_KEY, true, violations);
    }

    public static String normalizeSearchQuery(String raw, List<FieldViolation> violations) {
        String normalized = normalizeScalar(raw, "/q", "Search query", 0, MAX_SEARCH_QUERY, false, violations);
        if (normalized == null) {
            return null;
        }
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.length() < MIN_SEARCH_QUERY) {
            violations.add(new FieldViolation(
                    "/q", "Search query must be at least " + MIN_SEARCH_QUERY + " characters.", "MIN_LENGTH"));
            return null;
        }
        return lower;
    }

    public static String normalizeExactSearchPhoneOrNull(String normalizedQuery) {
        if (normalizedQuery == null) {
            return null;
        }
        String digitsOnly = stripPhoneFormatting(normalizedQuery);
        String tenDigit = stripIndiaDialPrefix(digitsOnly);
        return INDIA_MOBILE_PATTERN.matcher(tenDigit).matches() ? tenDigit : null;
    }

    public static String normalizeSearchLast4PhoneOrNull(String normalizedQuery) {
        if (normalizedQuery == null) {
            return null;
        }
        String trimmed = normalizedQuery.trim();
        return LAST4_PHONE_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    public static String escapeLikePattern(String query) {
        StringBuilder sb = new StringBuilder(query.length());
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    public static String maskEmail(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        int at = email.indexOf('@');
        if (at <= 1 || at >= email.length() - 1) {
            return "***";
        }
        return email.charAt(0) + "***" + email.substring(at);
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static String normalizeScalar(
            String raw,
            String pointer,
            String label,
            int maxLength,
            boolean required,
            List<FieldViolation> violations) {
        return normalizeScalar(raw, pointer, label, 1, maxLength, required, violations);
    }

    public static String normalizeScalar(
            String raw,
            String pointer,
            String label,
            int minLength,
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
        if (nfc.length() < minLength) {
            violations.add(new FieldViolation(
                    pointer, label + " must be at least " + minLength + " characters.", "MIN_LENGTH"));
            return nfc;
        }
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

    private static String stripPhoneFormatting(String scalar) {
        StringBuilder sb = new StringBuilder(scalar.length());
        for (int i = 0; i < scalar.length(); i++) {
            char c = scalar.charAt(i);
            if (c == ' ' || c == '-' || c == '(' || c == ')') {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String stripIndiaDialPrefix(String compact) {
        if (compact.startsWith("+91") && compact.length() == 13) {
            return compact.substring(3);
        }
        if (compact.startsWith("91") && compact.length() == 12) {
            return compact.substring(2);
        }
        if (compact.startsWith("0") && compact.length() == 11) {
            return compact.substring(1);
        }
        return compact;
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
