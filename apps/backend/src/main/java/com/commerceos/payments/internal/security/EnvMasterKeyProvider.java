package com.commerceos.payments.internal.security;

import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.config.PaymentStartupValidator;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.util.Objects;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Externalized environment-backed {@link MasterKeyProvider} supporting explicit KEK versioning
 * and fail-closed startup/runtime behavior when master key configuration is absent.
 */
@Component
public class EnvMasterKeyProvider implements MasterKeyProvider {

    private final PaymentProperties properties;

    public EnvMasterKeyProvider(PaymentProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public ResolvedKek activeKey() {
        String keyId = properties.activeKekId();
        SecretKey key = toAesKey(properties.masterEncryptionKey(), "commerceos.payments.master-encryption-key");
        return new ResolvedKek(keyId, key);
    }

    @Override
    public SecretKey resolveKeyById(String keyId) {
        if (keyId == null || keyId.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Missing payment KEK key identifier.");
        }
        String trimmed = keyId.trim();
        if (trimmed.equals(properties.activeKekId())) {
            return activeKey().key();
        }
        String previousRaw = properties.previousMasterKeys().get(trimmed);
        if (previousRaw == null || previousRaw.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Unknown or retired payment KEK identifier.");
        }
        return toAesKey(previousRaw, "commerceos.payments.previous-master-keys." + trimmed);
    }

    private static SecretKey toAesKey(String encodedKey, String propertyName) {
        if (encodedKey == null || encodedKey.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Payment master encryption key is not configured.");
        }
        try {
            byte[] decoded = PaymentStartupValidator.validateAes256Base64Key(encodedKey, propertyName);
            return new SecretKeySpec(decoded, "AES");
        } catch (IllegalStateException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Payment master encryption key configuration is invalid.");
        }
    }
}
