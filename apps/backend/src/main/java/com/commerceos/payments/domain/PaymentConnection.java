package com.commerceos.payments.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Immutable persisted domain aggregate representing a tenant-owned merchant payment gateway
 * connection without plaintext secrets.
 */
public record PaymentConnection(
        UUID id,
        UUID tenantId,
        String connectionRef,
        PaymentProvider provider,
        PaymentMode mode,
        String externalAccountId,
        String keyIdMasked,
        String encryptedCredentials,
        String encryptedWebhookSecret,
        long webhookSecretVersion,
        String previousEncryptedWebhookSecret,
        Long previousWebhookSecretVersion,
        Instant previousWebhookSecretExpiresAt,
        String encryptionKeyId,
        long credentialVersion,
        PaymentConnectionStatus status,
        PaymentConnectionValidationStatus validationStatus,
        Instant lastValidatedAt,
        String lastValidationError,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    private static final Pattern SAFE_CONNECTION_REF = Pattern.compile("^pconn_[A-Za-z0-9_-]{8,56}$");
    private static final Pattern SAFE_ACCOUNT_ID = Pattern.compile("^[A-Za-z0-9_-]{4,128}$");
    private static final Pattern SAFE_RZP_TEST_KEY = Pattern.compile("^rzp_test_[A-Za-z0-9]{6,55}$");
    private static final Pattern SAFE_RZP_LIVE_KEY = Pattern.compile("^rzp_live_[A-Za-z0-9]{6,55}$");

    public PaymentConnection(
            UUID id,
            UUID tenantId,
            String connectionRef,
            PaymentProvider provider,
            PaymentMode mode,
            String externalAccountId,
            String keyIdMasked,
            String encryptedCredentials,
            String encryptedWebhookSecret,
            String encryptionKeyId,
            long credentialVersion,
            PaymentConnectionStatus status,
            PaymentConnectionValidationStatus validationStatus,
            Instant lastValidatedAt,
            String lastValidationError,
            long version,
            Instant createdAt,
            Instant updatedAt) {
        this(
                id,
                tenantId,
                connectionRef,
                provider,
                mode,
                externalAccountId,
                keyIdMasked,
                encryptedCredentials,
                encryptedWebhookSecret,
                credentialVersion,
                null,
                null,
                null,
                encryptionKeyId,
                credentialVersion,
                status,
                validationStatus,
                lastValidatedAt,
                lastValidationError,
                version,
                createdAt,
                updatedAt);
    }

    public PaymentConnection {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(validationStatus, "validationStatus must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (connectionRef == null || !SAFE_CONNECTION_REF.matcher(connectionRef).matches()) {
            throw new IllegalArgumentException("Invalid connectionRef format");
        }
        if (credentialVersion < 1 || webhookSecretVersion < 1 || version < 1) {
            throw new IllegalArgumentException("credentialVersion, webhookSecretVersion and version must be >= 1");
        }
    }

    public static void validateInputCredentials(
            PaymentProvider provider,
            PaymentMode mode,
            String externalAccountId,
            String keyId,
            String keySecret,
            String webhookSecret) {
        List<FieldViolation> violations = new ArrayList<>();
        if (provider == null) {
            violations.add(new FieldViolation("/provider", "provider is required", "REQUIRED"));
        }
        if (mode == null) {
            violations.add(new FieldViolation("/mode", "mode is required", "REQUIRED"));
        }
        if (externalAccountId == null
                || !SAFE_ACCOUNT_ID.matcher(externalAccountId.trim()).matches()) {
            violations.add(new FieldViolation(
                    "/externalAccountId",
                    "externalAccountId must match ^[A-Za-z0-9_-]{4,128}$",
                    "INVALID_EXTERNAL_ACCOUNT_ID"));
        }
        validateKeyId(provider, mode, keyId, violations);
        validateSecretFields(keySecret, webhookSecret, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_CONFIGURATION_INVALID,
                    "Payment connection configuration failed validation.",
                    violations);
        }
    }

    private static void validateKeyId(
            PaymentProvider provider, PaymentMode mode, String keyId, List<FieldViolation> violations) {
        String trimmedKeyId = keyId == null ? "" : keyId.trim();
        if (provider == PaymentProvider.RAZORPAY && mode != null) {
            Pattern expected = mode == PaymentMode.TEST ? SAFE_RZP_TEST_KEY : SAFE_RZP_LIVE_KEY;
            if (!expected.matcher(trimmedKeyId).matches()) {
                String expectedPrefix = mode == PaymentMode.TEST ? "rzp_test_" : "rzp_live_";
                violations.add(new FieldViolation(
                        "/keyId",
                        "Razorpay " + mode + " mode requires keyId prefixed with " + expectedPrefix,
                        "MODE_KEY_MISMATCH"));
            }
            return;
        }
        if (trimmedKeyId.length() < 8 || trimmedKeyId.length() > 64) {
            violations.add(new FieldViolation("/keyId", "keyId length must be 8..64 chars", "INVALID_KEY_ID"));
        }
    }

    private static void validateSecretFields(String keySecret, String webhookSecret, List<FieldViolation> violations) {
        String trimmedSecret = keySecret == null ? "" : keySecret.trim();
        if (trimmedSecret.length() < 12 || trimmedSecret.length() > 128) {
            violations.add(
                    new FieldViolation("/keySecret", "keySecret length must be 12..128 chars", "INVALID_KEY_SECRET"));
        }
        if (webhookSecret != null && !webhookSecret.isBlank()) {
            String ws = webhookSecret.trim();
            if (ws.length() < 12 || ws.length() > 128) {
                violations.add(new FieldViolation(
                        "/webhookSecret", "webhookSecret length must be 12..128 chars", "INVALID_WEBHOOK_SECRET"));
            }
        }
    }

    public static String maskKeyId(String keyId) {
        String trimmed = Objects.requireNonNull(keyId, "keyId must not be null").trim();
        if (trimmed.length() <= 8) {
            return "****";
        }
        String prefix = trimmed.startsWith("rzp_test_") || trimmed.startsWith("rzp_live_")
                ? trimmed.substring(0, 9)
                : trimmed.substring(0, 4);
        String suffix = trimmed.substring(trimmed.length() - 4);
        return prefix + "****" + suffix;
    }

    @Override
    public String toString() {
        return "PaymentConnection[id="
                + id
                + ", tenantId="
                + tenantId
                + ", connectionRef="
                + connectionRef
                + ", provider="
                + provider
                + ", mode="
                + mode
                + ", keyIdMasked="
                + keyIdMasked
                + ", credentialVersion="
                + credentialVersion
                + ", status="
                + status
                + ", validationStatus="
                + validationStatus
                + "]";
    }
}
