package com.commerceos.shared.web;

import com.commerceos.shared.error.CommerceOsException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Shared tamper-evident HMAC-SHA256 keyset cursor signer/verifier bound to {@code tenantId},
 * {@code scope}, and {@code filterFingerprint}.
 */
public final class KeysetCursorCodec {

    public static final int MIN_HMAC_KEY_BYTES = 32;
    private static final String HMAC_ALG = "HmacSHA256";
    private static final int MAX_CURSOR_LEN = 512;
    private static final int EXPECTED_PARTS = 6;
    private static final Base64.Encoder B64_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DEC = Base64.getUrlDecoder();

    private final byte[] hmacKeyBytes;

    public KeysetCursorCodec(byte[] hmacKeyBytes) {
        if (hmacKeyBytes == null || hmacKeyBytes.length < MIN_HMAC_KEY_BYTES) {
            throw new IllegalArgumentException(
                    "HMAC cursor key must be at least " + MIN_HMAC_KEY_BYTES + " bytes (256 bits)");
        }
        this.hmacKeyBytes = hmacKeyBytes.clone();
    }

    public static KeysetCursorCodec fromConfiguredOrEphemeral(
            String configuredKeyBase64, String propertyName, boolean prodProfileActive) {
        if (configuredKeyBase64 != null && !configuredKeyBase64.isBlank()) {
            return new KeysetCursorCodec(decodeAndValidateKey(configuredKeyBase64, propertyName));
        }
        if (prodProfileActive) {
            throw new IllegalStateException("Missing required production key: " + propertyName);
        }
        byte[] ephemeral = new byte[MIN_HMAC_KEY_BYTES];
        new SecureRandom().nextBytes(ephemeral);
        return new KeysetCursorCodec(ephemeral);
    }

    public static byte[] decodeAndValidateKey(String encodedKey, String propertyName) {
        if (encodedKey == null || encodedKey.isBlank()) {
            throw new IllegalStateException("Missing required key: " + propertyName);
        }
        final byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encodedKey.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid Base64 key configured for " + propertyName, ex);
        }
        if (decoded.length < MIN_HMAC_KEY_BYTES) {
            throw new IllegalStateException(
                    propertyName + " must decode to at least " + MIN_HMAC_KEY_BYTES + " bytes (256 bits)");
        }
        return decoded;
    }

    public record DecodedCursor(Instant timestamp, UUID id) {}

    public String encode(UUID tenantId, String scope, String filterFingerprint, Instant timestamp, UUID id) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(filterFingerprint, "filterFingerprint must not be null");
        Objects.requireNonNull(timestamp, "timestamp must not be null");
        Objects.requireNonNull(id, "id must not be null");

        String payload = scope + "|" + tenantId + "|" + filterFingerprint + "|" + timestamp.getEpochSecond() + "|"
                + timestamp.getNano() + "|" + id;
        byte[] sig = computeHmac(payload);
        return B64_ENC.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + B64_ENC.encodeToString(sig);
    }

    public DecodedCursor decodeAndVerify(String rawCursor, UUID tenantId, String scope, String filterFingerprint) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(filterFingerprint, "filterFingerprint must not be null");
        String payload = verifySignedPayload(rawCursor);
        String[] parts = payload.split("\\|", -1);
        if (parts.length != EXPECTED_PARTS) {
            throw CommerceOsException.badRequest("Pagination cursor payload is invalid.");
        }
        if (!scope.equals(parts[0]) || !tenantId.toString().equals(parts[1])) {
            throw CommerceOsException.badRequest("Pagination cursor does not match the active workspace or resource.");
        }
        if (!filterFingerprint.equals(parts[2])) {
            throw CommerceOsException.badRequest("Pagination cursor does not match the active filter parameters.");
        }
        return parseCursorPosition(parts);
    }

    private String verifySignedPayload(String rawCursor) {
        if (rawCursor == null || rawCursor.isBlank() || rawCursor.length() > MAX_CURSOR_LEN) {
            throw CommerceOsException.badRequest("Pagination cursor format is invalid.");
        }
        String[] segments = rawCursor.trim().split("\\.");
        if (segments.length != 2) {
            throw CommerceOsException.badRequest("Pagination cursor format is invalid.");
        }
        final String payload;
        final byte[] providedSig;
        try {
            payload = new String(B64_DEC.decode(segments[0]), StandardCharsets.UTF_8);
            providedSig = B64_DEC.decode(segments[1]);
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.badRequest("Pagination cursor encoding is invalid.");
        }
        if (!MessageDigest.isEqual(computeHmac(payload), providedSig)) {
            throw CommerceOsException.badRequest("Pagination cursor signature is invalid.");
        }
        return payload;
    }

    private static DecodedCursor parseCursorPosition(String[] parts) {
        try {
            long seconds = Long.parseLong(parts[3]);
            int nanos = Integer.parseInt(parts[4]);
            if (nanos < 0 || nanos > 999_999_999) {
                throw CommerceOsException.badRequest("Pagination cursor timestamp is invalid.");
            }
            return new DecodedCursor(Instant.ofEpochSecond(seconds, nanos), UUID.fromString(parts[5]));
        } catch (RuntimeException ex) {
            throw CommerceOsException.badRequest("Pagination cursor timestamp or identity is invalid.");
        }
    }

    public String hmacSha256Hex(String payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        byte[] digest = computeHmac(payload);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private byte[] computeHmac(String payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKeyBytes, HMAC_ALG));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Unable to compute cursor HMAC.", ex);
        }
    }
}
