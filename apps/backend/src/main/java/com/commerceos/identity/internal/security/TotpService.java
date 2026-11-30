package com.commerceos.identity.internal.security;

import com.commerceos.identity.internal.config.AuthProperties;
import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.OptionalLong;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;

/**
 * RFC 6238 TOTP generation and verification backed by {@code com.eatthepath:java-otp}.
 */
@Service
public class TotpService {

    public static final int PERIOD_SECONDS = 30;
    public static final int DIGITS = 6;
    private static final int SECRET_BYTES = 20;
    private static final char[] BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final TimeBasedOneTimePasswordGenerator generator;
    private final AuthProperties properties;

    public TotpService(AuthProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.generator = new TimeBasedOneTimePasswordGenerator(Duration.ofSeconds(PERIOD_SECONDS), DIGITS);
    }

    public byte[] generateSecretBytes() {
        byte[] bytes = new byte[SECRET_BYTES];
        SECURE_RANDOM.nextBytes(bytes);
        return bytes;
    }

    public String encodeBase32(byte[] rawSecret) {
        StringBuilder encoded = new StringBuilder((rawSecret.length * 8 + 4) / 5);
        int buffer = 0;
        int bitsLeft = 0;
        for (byte b : rawSecret) {
            buffer = (buffer << 8) | (b & 0xFF);
            bitsLeft += 8;
            while (bitsLeft >= 5) {
                encoded.append(BASE32_ALPHABET[(buffer >> (bitsLeft - 5)) & 0x1F]);
                bitsLeft -= 5;
            }
        }
        if (bitsLeft > 0) {
            encoded.append(BASE32_ALPHABET[(buffer << (5 - bitsLeft)) & 0x1F]);
        }
        return encoded.toString();
    }

    public String buildProvisioningUri(String accountLabel, byte[] rawSecret) {
        String issuer = properties.totp().issuer();
        String base32Secret = encodeBase32(rawSecret);
        String encodedIssuer = urlEncode(issuer);
        String encodedLabel = urlEncode(issuer + ":" + accountLabel);
        return "otpauth://totp/"
                + encodedLabel
                + "?secret="
                + base32Secret
                + "&issuer="
                + encodedIssuer
                + "&algorithm=SHA1&digits="
                + DIGITS
                + "&period="
                + PERIOD_SECONDS;
    }

    /**
     * Verifies a 6-digit TOTP code across {@code currentStep +/- allowedDriftSteps} without
     * accepting previously consumed steps.
     *
     * @return matched TOTP timestep when valid; empty otherwise
     */
    public OptionalLong verifyCode(byte[] rawSecret, String candidateCode, Instant now, Long lastVerifiedStep) {
        if (rawSecret == null || rawSecret.length == 0 || candidateCode == null) {
            return OptionalLong.empty();
        }
        String trimmed = candidateCode.trim();
        if (!trimmed.matches("^[0-9]{6}$")) {
            return OptionalLong.empty();
        }
        SecretKey key = new SecretKeySpec(rawSecret, generator.getAlgorithm());
        long currentStep = Math.floorDiv(now.getEpochSecond(), PERIOD_SECONDS);
        int drift = Math.max(0, properties.totp().allowedDriftSteps());

        for (int offset = -drift; offset <= drift; offset++) {
            long step = currentStep + offset;
            if (lastVerifiedStep != null && step <= lastVerifiedStep) {
                continue;
            }
            Instant stepInstant = Instant.ofEpochSecond(step * PERIOD_SECONDS);
            String expected = formatCode(key, stepInstant);
            if (TokenDigest.constantTimeEquals(expected, trimmed)) {
                return OptionalLong.of(step);
            }
        }
        return OptionalLong.empty();
    }

    public String formatCodeForInstant(byte[] rawSecret, Instant instant) {
        SecretKey key = new SecretKeySpec(rawSecret, generator.getAlgorithm());
        return formatCode(key, instant);
    }

    private String formatCode(SecretKey key, Instant instant) {
        try {
            return generator.generateOneTimePasswordString(key, instant);
        } catch (InvalidKeyException ex) {
            throw new IllegalStateException("Failed to generate TOTP code", ex);
        }
    }

    private static String urlEncode(String raw) {
        return URLEncoder.encode(raw, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
