package com.commerceos.storefront.application;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.storefront.application.StorefrontPreviewDtos.PreviewTarget;
import com.commerceos.storefront.domain.PageStatus;
import com.commerceos.storefront.domain.ThemeStatus;
import com.commerceos.storefront.internal.config.StorefrontProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Signs and verifies short-lived, revision-bound, tenant-bound draft preview tokens using a
 * dedicated key derived via domain separation from {@code commerceos.storefront.preview.signing-key}
 * (or {@code commerceos.tenancy.internal-hmac-secret} with label {@code commerceos:storefront-preview-token:v1}).
 * Tokens are never valid as host-resolution signatures, merchant credentials, or shopper sessions.
 */
@Component
public class StorefrontPreviewTokenService {

    public static final String PURPOSE = "STOREFRONT_DRAFT_PREVIEW";
    public static final String REPLAY_POLICY = "MULTI_READ_READONLY";
    private static final String TOKEN_VERSION = "v1";
    private static final String KEY_DERIVATION_LABEL = "commerceos:storefront-preview-token:v1";
    private static final String HMAC_ALG = "HmacSHA256";
    private static final Duration FUTURE_SKEW = Duration.ofSeconds(30);
    private static final int MIN_KEY_BYTES = 32;
    private static final int MAX_TOKEN_LENGTH = 2048;

    private final StorefrontProperties properties;
    private final String fallbackMasterSecretB64;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public StorefrontPreviewTokenService(
            StorefrontProperties properties,
            @Value("${commerceos.tenancy.internal-hmac-secret:}") String fallbackMasterSecretB64,
            JsonMapper jsonMapper,
            Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.fallbackMasterSecretB64 = fallbackMasterSecretB64 == null ? "" : fallbackMasterSecretB64.trim();
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public record PreviewTokenClaims(
            String purpose,
            UUID previewId,
            UUID tenantId,
            String host,
            PreviewTarget target,
            UUID themeRevisionId,
            long themeVersion,
            ThemeStatus themeKind,
            String pageSlug,
            UUID pageId,
            PageStatus pageKind,
            long iat,
            long exp) {}

    public String sign(PreviewTokenClaims claims) {
        Objects.requireNonNull(claims, "claims must not be null");
        if (!PURPOSE.equals(claims.purpose())) {
            throw new IllegalArgumentException("Unsupported preview token purpose");
        }
        byte[] key = resolveDerivedKey();
        byte[] payloadBytes;
        try {
            payloadBytes = jsonMapper.writeValueAsBytes(claims);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize preview token claims", ex);
        }
        String payloadSegment = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes);
        String signingInput = TOKEN_VERSION + "." + payloadSegment;
        byte[] sig = hmacSha256(key, signingInput.getBytes(StandardCharsets.UTF_8));
        String sigSegment = Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
        return signingInput + "." + sigSegment;
    }

    public PreviewTokenClaims verify(String rawToken) {
        if (rawToken == null || rawToken.isBlank() || rawToken.length() > MAX_TOKEN_LENGTH) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token is missing or invalid.");
        }
        String trimmed = rawToken.trim();
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 3 || !TOKEN_VERSION.equals(parts[0])) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token format is invalid.");
        }
        byte[] key = resolveDerivedKey();
        String signingInput = parts[0] + "." + parts[1];
        byte[] expectedSig = hmacSha256(key, signingInput.getBytes(StandardCharsets.UTF_8));
        byte[] providedSig = decodeBase64Url(parts[2]);
        if (providedSig == null || !MessageDigest.isEqual(expectedSig, providedSig)) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token signature is invalid.");
        }
        byte[] payloadBytes = decodeBase64Url(parts[1]);
        if (payloadBytes == null) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token payload is malformed.");
        }
        PreviewTokenClaims claims;
        try {
            claims = jsonMapper.readValue(payloadBytes, PreviewTokenClaims.class);
        } catch (JacksonException ex) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token payload is unreadable.");
        }
        validateClaims(claims);
        return claims;
    }

    private void validateClaims(PreviewTokenClaims claims) {
        assertValidCoreClaims(claims);
        assertValidPageClaims(claims);
        assertValidTimeWindow(claims);
    }

    private static void assertValidCoreClaims(PreviewTokenClaims claims) {
        if (claims == null || !PURPOSE.equals(claims.purpose())) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token purpose is invalid.");
        }
        if (claims.previewId() == null || claims.tenantId() == null || claims.target() == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token identity claims are missing.");
        }
        if (claims.host() == null || claims.host().isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token host binding is missing.");
        }
        boolean validThemeKind = claims.themeKind() == ThemeStatus.DRAFT || claims.themeKind() == ThemeStatus.PUBLISHED;
        if (claims.themeRevisionId() == null || claims.themeVersion() < 1L || !validThemeKind) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token theme binding is invalid.");
        }
    }

    private static void assertValidPageClaims(PreviewTokenClaims claims) {
        if (claims.pageId() == null) {
            return;
        }
        if (claims.pageSlug() == null || claims.pageSlug().isBlank() || claims.pageKind() == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token page binding is invalid.");
        }
    }

    private void assertValidTimeWindow(PreviewTokenClaims claims) {
        long nowSec = clock.instant().getEpochSecond();
        if (claims.iat() > nowSec + FUTURE_SKEW.toSeconds()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token issued-at timestamp is invalid.");
        }
        if (claims.exp() <= nowSec) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token has expired.");
        }
        if (claims.exp() - claims.iat() > Duration.ofMinutes(31).toSeconds()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Preview token lifetime exceeds policy.");
        }
    }

    public Duration tokenTtl() {
        return properties.preview().tokenTtl();
    }

    public String buildPreviewUrl(String host, String token) {
        String normalizedHost = host.trim().toLowerCase(Locale.ROOT);
        String scheme = properties.preview().storefrontScheme();
        Integer port = properties.preview().storefrontPort();
        String portSuffix = (port != null && port > 0 && port != 80 && port != 443) ? ":" + port : "";
        return scheme + "://" + normalizedHost + portSuffix + "/preview/enter?token=" + token;
    }

    private byte[] resolveDerivedKey() {
        String explicit = properties.preview().signingKey();
        if (!explicit.isBlank()) {
            byte[] decoded = decodeSecretB64(explicit, "commerceos.storefront.preview.signing-key");
            return hmacSha256(decoded, KEY_DERIVATION_LABEL.getBytes(StandardCharsets.UTF_8));
        }
        if (!fallbackMasterSecretB64.isBlank()) {
            byte[] master = decodeSecretB64(fallbackMasterSecretB64, "commerceos.tenancy.internal-hmac-secret");
            return hmacSha256(master, KEY_DERIVATION_LABEL.getBytes(StandardCharsets.UTF_8));
        }
        throw CommerceOsException.of(
                ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Storefront preview signing key is not configured.");
    }

    private static byte[] decodeSecretB64(String b64, String propName) {
        try {
            byte[] decoded = Base64.getDecoder().decode(b64);
            if (decoded.length < MIN_KEY_BYTES) {
                throw new IllegalArgumentException(propName + " must decode to at least 32 bytes.");
            }
            return decoded;
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Preview signing key configuration error.");
        }
    }

    private static byte[] decodeBase64Url(String segment) {
        if (segment == null || segment.isEmpty() || !segment.matches("^[A-Za-z0-9_-]+$")) {
            return null;
        }
        try {
            return Base64.getUrlDecoder().decode(segment);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(key, HMAC_ALG));
            return mac.doFinal(input);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute preview token HMAC", ex);
        }
    }

    public static Instant toExpiresAt(long expSec) {
        return Instant.ofEpochSecond(expSec);
    }
}
