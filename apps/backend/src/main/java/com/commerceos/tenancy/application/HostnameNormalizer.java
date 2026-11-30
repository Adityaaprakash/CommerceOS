package com.commerceos.tenancy.application;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.net.IDN;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Strict RFC-1035 / RFC-1123 + IDNA host normalization utility preventing spoofing, header injection,
 * schemes, paths, wildcards, numeric IPs, and ambiguous comma-separated multi-host headers.
 */
public final class HostnameNormalizer {

    private static final int MAX_HOST_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;
    private static final Pattern DNS_LABEL_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$");
    private static final Pattern IPV4_PATTERN = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");
    private static final Pattern DIGITS_ONLY_PATTERN = Pattern.compile("^[0-9]+$");

    private HostnameNormalizer() {}

    public record NormalizedHostPort(String host, Integer port) {}

    public static String normalizeDomainName(String rawDomain) {
        NormalizedHostPort parsed = parseInternal(rawDomain, false);
        return parsed.host();
    }

    public static NormalizedHostPort normalizeRequestHostHeader(String rawHostHeader) {
        return parseInternal(rawHostHeader, true);
    }

    private static NormalizedHostPort parseInternal(String rawInput, boolean allowPort) {
        if (rawInput == null) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Hostname is required.");
        }
        String trimmed = rawInput.trim();
        if (trimmed.isEmpty()) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Hostname must not be blank.");
        }
        rejectUnsafeCharacters(trimmed);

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

        String ascii = toNormalizedAsciiHost(hostPart);
        validateDnsHost(ascii);
        return new NormalizedHostPort(ascii, port);
    }

    private static final String UNSAFE_HOST_CHARS = ",/\\?#@*[]";

    private static void rejectUnsafeCharacters(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch <= 0x20 || ch == 0x7F || UNSAFE_HOST_CHARS.indexOf(ch) >= 0) {
                throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Malformed hostname.");
            }
        }
        if (value.contains("://") || value.contains("..")) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Malformed hostname.");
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
