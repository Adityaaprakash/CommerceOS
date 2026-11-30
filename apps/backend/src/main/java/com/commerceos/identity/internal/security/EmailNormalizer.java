package com.commerceos.identity.internal.security;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Canonical email normalization without provider-specific dot or plus-address transformations.
 */
public final class EmailNormalizer {

    private static final int MAX_EMAIL_LENGTH = 320;
    private static final int MAX_LOCAL_PART = 64;
    private static final Pattern EMAIL_SYNTAX =
            Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$");
    private static final Pattern FORBIDDEN_CHARS = Pattern.compile("[\\p{Cntrl}\\s\\u202A-\\u202E\\u2066-\\u2069]");

    private EmailNormalizer() {}

    public static String normalizeAndValidate(String rawEmail) {
        if (rawEmail == null) {
            throw validationError("Email is required.");
        }
        String trimmed = Normalizer.normalize(rawEmail.trim(), Normalizer.Form.NFC);
        if (trimmed.isEmpty() || trimmed.length() > MAX_EMAIL_LENGTH) {
            throw validationError("Email length must be between 3 and 320 characters.");
        }
        if (FORBIDDEN_CHARS.matcher(trimmed).find()
                || !EMAIL_SYNTAX.matcher(trimmed).matches()) {
            throw validationError("Email address format is invalid.");
        }
        int atIndex = trimmed.indexOf('@');
        if (atIndex <= 0 || atIndex > MAX_LOCAL_PART) {
            throw validationError("Email local-part exceeds permitted length.");
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    public static String mask(String email) {
        if (email == null || email.isBlank()) {
            return "***";
        }
        int at = email.indexOf('@');
        if (at <= 1 || at >= email.length() - 1) {
            return "***";
        }
        return email.charAt(0) + "***" + email.substring(at);
    }

    private static CommerceOsException validationError(String message) {
        return CommerceOsException.validationFailed(
                "Email validation failed.", List.of(new FieldViolation("/email", message, "INVALID_EMAIL")));
    }
}
