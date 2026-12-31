package com.commerceos.tenancy.application;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.net.IDN;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Strict RFC-1035 / RFC-1123 + IDNA host normalization utility preventing spoofing, header injection,
 * schemes, paths, wildcards, numeric IPs, ambiguous Unicode, and comma-separated multi-host headers.
 */
public final class HostnameNormalizer {

    private static final int MAX_HOST_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;
    private static final Pattern DNS_LABEL_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$");
    private static final Pattern IPV4_PATTERN = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");
    private static final Pattern DIGITS_ONLY_PATTERN = Pattern.compile("^[0-9]+$");
    private static final String UNSAFE_HOST_CHARS = ",/\\?#@*[]%";
    private static final String CONFUSABLE_DOT_CHARS = "\u3002\uFF0E\uFF61";

    private HostnameNormalizer() {}

    public record NormalizedHostPort(String host, Integer port) {}

    public static String normalizeDomainName(String rawDomain) {
        NormalizedHostPort parsed = parseInternal(rawDomain, false, false);
        return parsed.host();
    }

    /**
     * Canonical normalization for merchant-submitted custom domain names.
     *
     * <p>Trims outer whitespace, rejects invisible/bidi/control/fullwidth/mixed-script characters,
     * allows at most one trailing ASCII FQDN dot, applies NFC + IDNA STD3 ASCII conversion, and
     * delegates final verification to the same DNS label rules as {@link #normalizeDomainName}.
     */
    public static String normalizeCustomDomainInput(String rawDomain) {
        NormalizedHostPort parsed = parseInternal(rawDomain, false, true);
        return parsed.host();
    }

    public static NormalizedHostPort normalizeRequestHostHeader(String rawHostHeader) {
        return parseInternal(rawHostHeader, true, false);
    }

    private static NormalizedHostPort parseInternal(String rawInput, boolean allowPort, boolean allowTrailingDot) {
        if (rawInput == null) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Hostname is required.");
        }
        String trimmed = rawInput.trim();
        if (trimmed.isEmpty()) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Hostname must not be blank.");
        }
        rejectUnsafeCharacters(trimmed, allowTrailingDot);

        String hostPart = trimmed;
        Integer port = null;
        int colonIdx = trimmed.indexOf(':');
        if (colonIdx != -1) {
            if (!allowPort || colonIdx != trimmed.lastIndexOf(':')) {
                throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Invalid hostname or unexpected port.");
            }
            String portStr = trimmed.substring(colonIdx + 1);
            hostPart = trimmed.substring(0, colonIdx);
            port = parsePort(portStr);
        }

        if (allowTrailingDot && hostPart.endsWith(".")) {
            if (hostPart.length() == 1 || hostPart.endsWith("..")) {
                throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Malformed hostname dots.");
            }
            hostPart = hostPart.substring(0, hostPart.length() - 1);
        }

        String nfc = Normalizer.normalize(hostPart, Normalizer.Form.NFC);
        if (allowTrailingDot) {
            rejectMixedConfusableScripts(nfc);
        }
        String ascii = toNormalizedAsciiHost(nfc);
        validateDnsHost(ascii);
        return new NormalizedHostPort(ascii, port);
    }

    private static void rejectUnsafeCharacters(String value, boolean strictUnicode) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch <= 0x20 || ch == 0x7F || UNSAFE_HOST_CHARS.indexOf(ch) >= 0) {
                throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Malformed hostname.");
            }
            if (strictUnicode && isDisallowedUnicodeChar(ch)) {
                throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Disallowed Unicode character in hostname.");
            }
        }
        if (value.contains("://") || value.contains("..")) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Malformed hostname.");
        }
    }

    private static boolean isDisallowedUnicodeChar(char ch) {
        if (CONFUSABLE_DOT_CHARS.indexOf(ch) >= 0 || Character.isWhitespace(ch)) {
            return true;
        }
        int type = Character.getType(ch);
        return type == Character.CONTROL
                || type == Character.FORMAT
                || type == Character.SURROGATE
                || type == Character.UNASSIGNED
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR
                || type == Character.SPACE_SEPARATOR;
    }

    private static void rejectMixedConfusableScripts(String host) {
        String[] labels = host.split("\\.", -1);
        for (String label : labels) {
            boolean hasLatin = false;
            boolean hasCyrillic = false;
            boolean hasGreek = false;
            for (int i = 0; i < label.length(); ) {
                int cp = label.codePointAt(i);
                i += Character.charCount(cp);
                Character.UnicodeScript script = Character.UnicodeScript.of(cp);
                if (script == Character.UnicodeScript.LATIN) {
                    hasLatin = true;
                } else if (script == Character.UnicodeScript.CYRILLIC) {
                    hasCyrillic = true;
                } else if (script == Character.UnicodeScript.GREEK) {
                    hasGreek = true;
                }
            }
            int confusableScripts = (hasLatin ? 1 : 0) + (hasCyrillic ? 1 : 0) + (hasGreek ? 1 : 0);
            if (confusableScripts > 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.BAD_REQUEST, "Mixed-script hostnames are rejected to prevent spoofing.");
            }
        }
    }

    private static int parsePort(String portStr) {
        if (portStr.isEmpty()
                || portStr.length() > 5
                || !DIGITS_ONLY_PATTERN.matcher(portStr).matches()) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Malformed hostname port.");
        }
        int parsed = Integer.parseInt(portStr);
        if (parsed < 1 || parsed > 65535) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Hostname port out of range.");
        }
        return parsed;
    }

    private static String toNormalizedAsciiHost(String hostPart) {
        if (hostPart.isEmpty() || hostPart.startsWith(".") || hostPart.endsWith(".")) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Malformed hostname dots.");
        }
        final String ascii;
        try {
            ascii = IDN.toASCII(hostPart, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Invalid internationalized hostname.");
        }
        if (ascii.length() < 3 || ascii.length() > MAX_HOST_LENGTH) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Hostname length out of bounds.");
        }
        return ascii;
    }

    private static void validateDnsHost(String host) {
        if (IPV4_PATTERN.matcher(host).matches()) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "IP literals are not valid domain hostnames.");
        }
        String[] labels = host.split("\\.", -1);
        if (labels.length < 2) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Hostname must include a domain label and TLD.");
        }
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i];
            if (label.isEmpty()
                    || label.length() > MAX_LABEL_LENGTH
                    || !DNS_LABEL_PATTERN.matcher(label).matches()) {
                throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Invalid DNS label in hostname.");
            }
        }
        if (DIGITS_ONLY_PATTERN.matcher(labels[labels.length - 1]).matches()) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Top-level domain label must not be numeric.");
        }
    }
}
