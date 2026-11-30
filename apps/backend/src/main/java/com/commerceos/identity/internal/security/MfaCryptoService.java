package com.commerceos.identity.internal.security;

import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;

/**
 * Authenticated AES-256-GCM encryption boundary for MFA TOTP secrets bound via AAD to
 * {@code audience:userId:factorId}. Fails closed if no key is configured.
 */
@Service
public class MfaCryptoService {

    private static final String PREFIX = "v1:";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int AES_256_BYTES = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final AuthProperties properties;

    public MfaCryptoService(AuthProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    public String encrypt(AuthAudience audience, UUID userId, UUID factorId, byte[] secretBytes) {
        Objects.requireNonNull(secretBytes, "secretBytes must not be null");
        SecretKey key = resolveMasterKey();
        byte[] iv = new byte[IV_LENGTH];
        SECURE_RANDOM.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(audience, userId, factorId));
            byte[] cipherText = cipher.doFinal(secretBytes);
            return PREFIX
                    + Base64.getEncoder().encodeToString(iv)
                    + ":"
                    + Base64.getEncoder().encodeToString(cipherText);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to encrypt MFA secret", ex);
        }
    }

    public byte[] decrypt(AuthAudience audience, UUID userId, UUID factorId, String encodedPayload) {
        if (encodedPayload == null || !encodedPayload.startsWith(PREFIX)) {
            throw CommerceOsException.of(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "MFA secret format invalid.");
        }
        SecretKey key = resolveMasterKey();
        String[] parts = encodedPayload.substring(PREFIX.length()).split(":", 2);
        if (parts.length != 2) {
            throw CommerceOsException.of(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "MFA secret payload corrupt.");
        }
        try {
            byte[] iv = Base64.getDecoder().decode(parts[0]);
            byte[] cipherText = Base64.getDecoder().decode(parts[1]);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(audience, userId, factorId));
            return cipher.doFinal(cipherText);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "MFA secret could not be verified.");
        }
    }

    private SecretKey resolveMasterKey() {
        String rawKey = properties.mfaEncryptionKey();
        if (rawKey == null || rawKey.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "MFA encryption key is not configured.");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(rawKey.trim());
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "MFA encryption key configuration is invalid.");
        }
        if (decoded.length != AES_256_BYTES) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "MFA encryption key must be 256 bits.");
        }
        return new SecretKeySpec(decoded, "AES");
    }

    private static byte[] aad(AuthAudience audience, UUID userId, UUID factorId) {
        String context = audience.name() + ":" + userId + ":" + factorId;
        return context.getBytes(StandardCharsets.UTF_8);
    }
}
