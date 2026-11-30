package com.commerceos.tenancy.internal.security;

import com.commerceos.tenancy.application.HostnameNormalizer;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Verifies HMAC-SHA256 internal ingress host headers signed by trusted edge proxies (e.g. Caddy).
 * Binds method, request URI path, epoch-second timestamp, and normalized host into the MAC input.
 */
@Component
public class InternalHostSignatureVerifier {

    public static final String HEADER_INTERNAL_HOST = "X-Internal-Tenant-Host";
    public static final String HEADER_INTERNAL_TIMESTAMP = "X-Internal-Tenant-Timestamp";
    public static final String HEADER_INTERNAL_SIGNATURE = "X-Internal-Tenant-Signature";

    private static final String DOMAIN_PREFIX = "STOREFRONT_HOST";
    private static final String HMAC_ALG = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final TenancyProperties properties;
    private final Clock clock;

    public InternalHostSignatureVerifier(TenancyProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public boolean verify(
            String method, String requestUriPath, String rawHost, String rawTimestamp, String rawSignature) {
        String encodedSecret = properties.internalHmacSecret();
        if (isAnyBlank(encodedSecret, method, requestUriPath, rawHost, rawTimestamp, rawSignature)) {
            return false;
        }
        String normalizedHost = normalizeHostOrNull(rawHost);
        Long epochSeconds = parseValidTimestampOrNull(rawTimestamp);
        if (normalizedHost == null || epochSeconds == null) {
            return false;
        }

        byte[] expectedBytes = computeSignatureBytes(
                encodedSecret,
                method.toUpperCase(Locale.ROOT),
                requestUriPath,
                Long.toString(epochSeconds),
                normalizedHost);
        byte[] providedBytes = decodeHex(rawSignature.trim());
        return expectedBytes != null && providedBytes != null && MessageDigest.isEqual(expectedBytes, providedBytes);
    }

    private String normalizeHostOrNull(String rawHost) {
        try {
            return HostnameNormalizer.normalizeRequestHostHeader(rawHost).host();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private Long parseValidTimestampOrNull(String rawTimestamp) {
        final long epochSeconds;
        try {
            epochSeconds = Long.parseLong(rawTimestamp.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
        Instant now = clock.instant();
        Instant signedAt = Instant.ofEpochSecond(epochSeconds);
        Instant earliestAllowed = now.minus(properties.internalSignatureTtl());
        Instant latestAllowed = now.plus(properties.internalSignatureFutureSkew());
        if (signedAt.isBefore(earliestAllowed) || signedAt.isAfter(latestAllowed)) {
            return null;
        }
        return epochSeconds;
    }

    private static boolean isAnyBlank(String... values) {
        for (String value : values) {
            if (value == null || value.isBlank()) {
                return true;
            }
        }
        return false;
    }

    public static String signHex(
            String base64Secret, String method, String requestUriPath, long epochSeconds, String normalizedHost) {
        byte[] sig = computeSignatureBytes(
                base64Secret,
                method.toUpperCase(Locale.ROOT),
                requestUriPath,
                Long.toString(epochSeconds),
                HostnameNormalizer.normalizeRequestHostHeader(normalizedHost).host());
        if (sig == null) {
            throw new IllegalStateException("Failed to sign internal host header");
        }
        return HEX.formatHex(sig);
    }

    private static byte[] computeSignatureBytes(
            String base64Secret, String method, String requestUriPath, String timestamp, String normalizedHost) {
        try {
            byte[] secret = java.util.Base64.getDecoder().decode(base64Secret.trim());
            if (secret.length < 32) {
                return null;
            }
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secret, HMAC_ALG));
            String canonicalPayload =
                    DOMAIN_PREFIX + "\n" + method + "\n" + requestUriPath + "\n" + timestamp + "\n" + normalizedHost;
            return mac.doFinal(canonicalPayload.getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException | GeneralSecurityException ex) {
            return null;
        }
    }

    private static byte[] decodeHex(String hex) {
        if (hex.length() != 64) {
            return null;
        }
        try {
            return HEX.parseHex(hex.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
