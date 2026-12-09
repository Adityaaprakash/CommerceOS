package com.commerceos.fulfilment.internal.security;

import com.commerceos.fulfilment.internal.config.ShippingProperties;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.EnvelopeAesGcmCodec;
import java.util.Objects;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Externalized environment-backed shipping KEK provider supporting explicit key versioning and
 * fail-closed decryption when shipping master key material is absent.
 */
@Component
public class ShippingMasterKeyProvider {

    private final ShippingProperties properties;
    private final Environment environment;

    public ShippingMasterKeyProvider(ShippingProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    public record ResolvedKek(String keyId, SecretKey key) {}

    public ResolvedKek activeKey() {
        String keyId = resolveActiveKekId();
        String raw = resolveActiveRawKey();
        return new ResolvedKek(keyId, toAesKey(raw, "commerceos.shipping.master-encryption-key"));
    }

    public SecretKey resolveKeyById(String keyId) {
        if (keyId == null || keyId.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Missing shipping KEK key identifier.");
        }
        String trimmed = keyId.trim();
        if (trimmed.equals(resolveActiveKekId())) {
            return activeKey().key();
        }
        String previousRaw = properties.previousMasterKeys().get(trimmed);
        if (previousRaw == null || previousRaw.isBlank()) {
            previousRaw = environment.getProperty("commerceos.payments.previous-master-keys." + trimmed);
        }
        if (previousRaw == null || previousRaw.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Unknown or retired shipping KEK identifier.");
        }
        return toAesKey(previousRaw, "commerceos.shipping.previous-master-keys." + trimmed);
    }

    private String resolveActiveKekId() {
        String configured = environment.getProperty("commerceos.shipping.active-kek-id");
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        String paymentKekId = environment.getProperty("commerceos.payments.active-kek-id");
        return paymentKekId != null && !paymentKekId.isBlank() ? paymentKekId.trim() : properties.activeKekId();
    }

    private String resolveActiveRawKey() {
        if (properties.masterEncryptionKey() != null
                && !properties.masterEncryptionKey().isBlank()) {
            return properties.masterEncryptionKey();
        }
        return environment.getProperty("commerceos.payments.master-encryption-key");
    }

    private static SecretKey toAesKey(String encodedKey, String propertyName) {
        if (encodedKey == null || encodedKey.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Shipping master encryption key is not configured.");
        }
        try {
            byte[] decoded = EnvelopeAesGcmCodec.validateAes256Base64Key(encodedKey, propertyName);
            return new SecretKeySpec(decoded, "AES");
        } catch (IllegalStateException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Shipping master encryption key configuration is invalid.");
        }
    }
}
