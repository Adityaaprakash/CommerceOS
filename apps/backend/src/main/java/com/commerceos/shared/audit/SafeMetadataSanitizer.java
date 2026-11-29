package com.commerceos.shared.audit;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Defense-in-depth sanitizer for restricted audit diffs and outbox summary payloads.
 * Callers MUST still construct explicit, minimal diffs/summaries without raw request DTOs,
 * credentials, or unnecessary PII; key/pattern matching is a secondary safeguard, not a
 * substitute for restricted input contracts.
 */
public final class SafeMetadataSanitizer {

    public static final String REDACTED = "[REDACTED]";

    private static final java.util.Set<String> SENSITIVE_KEY_TOKENS =
            java.util.Set.of(
                    "password",
                    "passwd",
                    "passphrase",
                    "secret",
                    "token",
                    "apikey",
                    "authorization",
                    "cookie",
                    "cvv",
                    "cvc",
                    "pan",
                    "card",
                    "pin",
                    "credential",
                    "credentials",
                    "privatekey",
                    "totp",
                    "otp");

    private static final Pattern KEY_BOUNDARY_SPLIT =
            Pattern.compile(
                    "[^A-Za-z0-9]+|(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");

    private static final Pattern INLINE_SECRET_PATTERN =
            Pattern.compile(
                    "(?i)(bearer\\s+[A-Za-z0-9._-]+|eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+|rzp_(test|live)_[A-Za-z0-9]+|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]+|jdbc:postgresql://[^\\s]+)");

    private SafeMetadataSanitizer() {}

    public static Map<String, Object> sanitizeMap(Map<String, ?> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : source.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                continue;
            }
            if (isSensitiveKey(entry.getKey())) {
                sanitized.put(entry.getKey(), REDACTED);
            } else {
                sanitized.put(entry.getKey(), sanitizeValue(entry.getValue()));
            }
        }
        return Collections.unmodifiableMap(sanitized);
    }

    public static String sanitizeSummary(String text, int maxLength) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String singleLine = text.replace('\r', ' ').replace('\n', ' ').trim();
        String redacted = INLINE_SECRET_PATTERN.matcher(singleLine).replaceAll(REDACTED);
        if (redacted.length() <= maxLength) {
            return redacted;
        }
        return redacted.substring(0, Math.max(0, maxLength));
    }

    private static boolean isSensitiveKey(String key) {
        String[] rawTokens = KEY_BOUNDARY_SPLIT.split(key.trim());
        String prevLower = null;
        for (String rawToken : rawTokens) {
            if (rawToken.isEmpty()) {
                continue;
            }
            String lower = rawToken.toLowerCase(Locale.ROOT);
            if (SENSITIVE_KEY_TOKENS.contains(lower)) {
                return true;
            }
            if (prevLower != null && SENSITIVE_KEY_TOKENS.contains(prevLower + lower)) {
                return true;
            }
            prevLower = lower;
        }
        return false;
    }

    private static Object sanitizeValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> nestedMap) {
            Map<String, Object> converted = new LinkedHashMap<>();
            for (Map.Entry<?, ?> nestedEntry : nestedMap.entrySet()) {
                if (nestedEntry.getKey() != null) {
                    converted.put(String.valueOf(nestedEntry.getKey()), nestedEntry.getValue());
                }
            }
            return sanitizeMap(converted);
        }
        if (value instanceof Collection<?> collection) {
            List<Object> items = new ArrayList<>(collection.size());
            for (Object item : collection) {
                items.add(sanitizeValue(item));
            }
            return Collections.unmodifiableList(items);
        }
        if (value instanceof String str) {
            return sanitizeSummary(str, 1024);
        }
        return value;
    }
}
