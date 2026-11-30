package com.commerceos.identity.internal.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Cryptographic CSPRNG token generator and SHA-256 hex digest helper for sessions,
 * verification tokens, reset tokens, and recovery codes.
 */
public final class TokenDigest {

    private static final int TOKEN_BYTES = 32;
    private static final char[] RECOVERY_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final HexFormat HEX_LOWER = HexFormat.of();

    private TokenDigest() {}

    public static String generateOpaqueToken() {
        byte[] random = new byte[TOKEN_BYTES];
        SECURE_RANDOM.nextBytes(random);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    public static String sha256Hex(String rawToken) {
        if (rawToken == null || rawToken.isEmpty()) {
            throw new IllegalArgumentException("rawToken must not be empty");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HEX_LOWER.formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    public static List<String> generateRecoveryCodes(int count) {
        List<String> codes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            StringBuilder sb = new StringBuilder(9);
            for (int c = 0; c < 8; c++) {
                if (c == 4) {
                    sb.append('-');
                }
                sb.append(RECOVERY_ALPHABET[SECURE_RANDOM.nextInt(RECOVERY_ALPHABET.length)]);
            }
            codes.add(sb.toString());
        }
        return List.copyOf(codes);
    }

    public static String normalizeRecoveryCode(String input) {
        if (input == null) {
            return "";
        }
        StringBuilder cleaned = new StringBuilder();
        for (int i = 0; i < input.length(); i++) {
            char ch = Character.toUpperCase(input.charAt(i));
            if ((ch >= '0' && ch <= '9') || (ch >= 'A' && ch <= 'Z')) {
                cleaned.append(ch);
            }
        }
        return cleaned.toString().toUpperCase(Locale.ROOT);
    }
}
