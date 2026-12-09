package com.commerceos.fulfilment.internal.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.stereotype.Component;

/** Constant-time webhook shared-secret verifier for Shiprocket {@code x-api-key} headers. */
@Component
public class ShippingWebhookSecretVerifier {

    public boolean isValidApiKeyFormat(String supplied) {
        return supplied != null && !supplied.isBlank() && supplied.trim().length() <= 256;
    }

    public boolean verifyConstantTime(String expectedSecret, String suppliedHeader) {
        if (expectedSecret == null || expectedSecret.isBlank() || !isValidApiKeyFormat(suppliedHeader)) {
            return false;
        }
        byte[] expectedDigest = sha256(expectedSecret.trim());
        byte[] suppliedDigest = sha256(suppliedHeader.trim());
        return MessageDigest.isEqual(expectedDigest, suppliedDigest);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
