package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.internal.config.CatalogProperties;
import com.commerceos.catalog.internal.config.CatalogStartupValidator;
import com.commerceos.shared.error.CommerceOsException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Tamper-evident, tenant-bound, filter-bound keyset pagination cursor codec using HMAC-SHA256.
 * Prevents cross-tenant cursor reuse, arbitrary offset tampering, and filter mismatch replay.
 * Production deployments require a configured {@code >= 32}-byte Base64 signing key; non-prod
 * local/test profiles may fall back to an ephemeral process-local CSPRNG key.
 */
@Component
public class CatalogCursorCodec {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final int EXPECTED_PARTS = 6;
    private static final int EXPECTED_TYPED_PARTS = 7;
    private static final int MAX_CURSOR_LEN = 512;
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder B64_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DEC = Base64.getUrlDecoder();

    private final byte[] hmacKeyBytes;

    @Autowired
    public CatalogCursorCodec(CatalogProperties properties, Environment environment) {
        this(
                properties != null ? properties.cursorHmacKey() : null,
                environment != null
                        && Arrays.asList(environment.getActiveProfiles()).contains("prod"));
    }

    public CatalogCursorCodec(String configuredKeyBase64, boolean prodProfileActive) {
        if (configuredKeyBase64 != null && !configuredKeyBase64.isBlank()) {
            this.hmacKeyBytes = CatalogStartupValidator.decodeAndValidateKey(
                    configuredKeyBase64, "commerceos.catalog.cursor-hmac-key");
        } else if (prodProfileActive) {
            throw new IllegalStateException("Missing required production key: commerceos.catalog.cursor-hmac-key");
        } else {
            byte[] ephemeral = new byte[CatalogStartupValidator.MIN_CURSOR_KEY_BYTES];
            new SecureRandom().nextBytes(ephemeral);
            this.hmacKeyBytes = ephemeral;
        }
    }

    public record DecodedCursor(Instant createdAt, UUID id) {}

    public record DecodedTypedCursor(String sortMode, long primaryKey, long secondaryKey, UUID id) {}

    public String encode(UUID tenantId, String scope, String filterFingerprint, Instant createdAt, UUID id) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(filterFingerprint, "filterFingerprint must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(id, "id must not be null");

        String payload = scope + "|" + tenantId + "|" + filterFingerprint + "|" + createdAt.getEpochSecond() + "|"
                + createdAt.getNano() + "|" + id;
        byte[] sig = computeHmac(payload);
        String token =
                B64_ENC.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + B64_ENC.encodeToString(sig);
        return token;
    }

    public DecodedCursor decodeAndVerify(String rawCursor, UUID tenantId, String scope, String filterFingerprint) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(filterFingerprint, "filterFingerprint must not be null");
        if (rawCursor == null || rawCursor.isBlank() || rawCursor.length() > 512) {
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

        byte[] expectedSig = computeHmac(payload);
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            throw CommerceOsException.badRequest("Pagination cursor signature is invalid.");
        }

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
        try {
            long seconds = Long.parseLong(parts[3]);
            int nanos = Integer.parseInt(parts[4]);
            UUID id = UUID.fromString(parts[5]);
            return new DecodedCursor(Instant.ofEpochSecond(seconds, nanos), id);
        } catch (RuntimeException ex) {
            throw CommerceOsException.badRequest("Pagination cursor timestamp or identifier is invalid.");
        }
    }

    public String encodeTyped(
            UUID tenantId,
            String scope,
            String filterFingerprint,
            String sortMode,
            long primaryKey,
            long secondaryKey,
            UUID id) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(filterFingerprint, "filterFingerprint must not be null");
        Objects.requireNonNull(sortMode, "sortMode must not be null");
        Objects.requireNonNull(id, "id must not be null");

        String digest = fingerprintDigest(filterFingerprint);
        String payload = scope + "|" + tenantId + "|" + digest + "|" + sortMode + "|" + primaryKey + "|" + secondaryKey
                + "|" + id;
        byte[] sig = computeHmac(payload);
        return B64_ENC.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + B64_ENC.encodeToString(sig);
    }

    public DecodedTypedCursor decodeTypedAndVerify(
            String rawCursor, UUID tenantId, String scope, String filterFingerprint, String expectedSortMode) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(filterFingerprint, "filterFingerprint must not be null");
        Objects.requireNonNull(expectedSortMode, "expectedSortMode must not be null");

        String payload = verifyAndDecodePayload(rawCursor);
        String[] parts = payload.split("\\|", -1);
        if (parts.length != EXPECTED_TYPED_PARTS) {
            throw CommerceOsException.badRequest("Pagination cursor payload is invalid.");
        }
        if (!scope.equals(parts[0]) || !tenantId.toString().equals(parts[1])) {
            throw CommerceOsException.badRequest("Pagination cursor does not match the active workspace or resource.");
        }
        if (!fingerprintDigest(filterFingerprint).equals(parts[2])) {
            throw CommerceOsException.badRequest("Pagination cursor does not match the active filter parameters.");
        }
        if (!expectedSortMode.equals(parts[3])) {
            throw CommerceOsException.badRequest("Pagination cursor does not match the active sort order.");
        }
        try {
            long primary = Long.parseLong(parts[4]);
            long secondary = Long.parseLong(parts[5]);
            UUID id = UUID.fromString(parts[6]);
            return new DecodedTypedCursor(parts[3], primary, secondary, id);
        } catch (RuntimeException ex) {
            throw CommerceOsException.badRequest("Pagination cursor keyset values are invalid.");
        }
    }

    private String verifyAndDecodePayload(String rawCursor) {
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
        byte[] expectedSig = computeHmac(payload);
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            throw CommerceOsException.badRequest("Pagination cursor signature is invalid.");
        }
        return payload;
    }

    private static String fingerprintDigest(String rawFingerprint) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(rawFingerprint.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(hash).substring(0, 32);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private byte[] computeHmac(String payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKeyBytes, HMAC_ALG));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Unable to compute cursor HMAC", ex);
        }
    }
}
