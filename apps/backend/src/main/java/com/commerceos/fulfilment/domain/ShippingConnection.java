package com.commerceos.fulfilment.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Immutable persisted domain aggregate representing a tenant-owned merchant shipping provider
 * connection without plaintext API credentials or webhook secrets.
 */
public record ShippingConnection(
        UUID id,
        UUID tenantId,
        String connectionRef,
        ShippingProvider provider,
        ShippingMode mode,
        String externalAccountId,
        String pickupLocationName,
        String emailMasked,
        String encryptedCredentials,
        String encryptedWebhookSecret,
        long webhookSecretVersion,
        String previousEncryptedWebhookSecret,
        Long previousWebhookSecretVersion,
        Instant previousWebhookSecretExpiresAt,
        String encryptionKeyId,
        long credentialVersion,
        ShippingConnectionStatus status,
        ShippingConnectionValidationStatus validationStatus,
        Instant lastValidatedAt,
        String lastValidationError,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    private static final Pattern SAFE_CONNECTION_REF = Pattern.compile("^sconn_[A-Za-z0-9_-]{8,56}$");
    private static final Pattern SAFE_ACCOUNT_ID = Pattern.compile("^[A-Za-z0-9_.@+-]{2,128}$");
    private static final Pattern SAFE_EMAIL = Pattern.compile("^[^\\s@]{1,64}@[^\\s@]{1,63}\\.[^\\s@]{2,63}$");
    private static final Pattern CONTROL_OR_BIDI = Pattern.compile("[\\p{Cntrl}\\u202A-\\u202E\\u2066-\\u2069]");

    public ShippingConnection(
            UUID id,
            UUID tenantId,
            String connectionRef,
            ShippingProvider provider,
            ShippingMode mode,
            String externalAccountId,
            String pickupLocationName,
            String emailMasked,
            String encryptedCredentials,
            String encryptedWebhookSecret,
            String encryptionKeyId,
            long credentialVersion,
            ShippingConnectionStatus status,
            ShippingConnectionValidationStatus validationStatus,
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
                pickupLocationName,
                emailMasked,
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

    public ShippingConnection {
        validateRequiredObjects(id, tenantId, provider, mode, status, validationStatus, createdAt, updatedAt);
        validateScalarFields(
                connectionRef,
                externalAccountId,
                pickupLocationName,
                emailMasked,
                encryptedCredentials,
                webhookSecretVersion,
                credentialVersion,
                version);
    }

    private static void validateRequiredObjects(
            UUID id,
            UUID tenantId,
            ShippingProvider provider,
            ShippingMode mode,
            ShippingConnectionStatus status,
            ShippingConnectionValidationStatus validationStatus,
            Instant createdAt,
            Instant updatedAt) {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(validationStatus, "validationStatus must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    private static void validateScalarFields(
            String connectionRef,
            String externalAccountId,
            String pickupLocationName,
            String emailMasked,
            String encryptedCredentials,
            long webhookSecretVersion,
            long credentialVersion,
            long version) {
        if (connectionRef == null || !SAFE_CONNECTION_REF.matcher(connectionRef).matches()) {
            throw new IllegalArgumentException("Invalid shipping connectionRef format");
        }
        requireBoundedText(externalAccountId, "externalAccountId");
        requireBoundedText(pickupLocationName, "pickupLocationName");
        requireBoundedText(emailMasked, "emailMasked");
        if (encryptedCredentials == null || encryptedCredentials.isBlank()) {
            throw new IllegalArgumentException("encryptedCredentials must not be blank");
        }
        if (webhookSecretVersion < 1L || credentialVersion < 1L || version < 1L) {
            throw new IllegalArgumentException("Versions must be >= 1");
        }
    }

    private static void requireBoundedText(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 128) {
            throw new IllegalArgumentException(field + " length must be 1..128");
        }
    }

    public static void validateInputCredentials(
            ShippingProvider provider,
            ShippingMode mode,
            String externalAccountId,
            String pickupLocationName,
            String apiEmail,
            String apiPassword,
            String webhookSecret) {
        List<FieldViolation> violations = new ArrayList<>();
        if (provider == null) {
            violations.add(new FieldViolation("/provider", "provider is required.", "REQUIRED"));
        }
        if (mode == null) {
            violations.add(new FieldViolation("/mode", "mode is required.", "REQUIRED"));
        }
        validateAccountAndPickup(externalAccountId, pickupLocationName, violations);
        validateEmailAndPassword(apiEmail, apiPassword, violations);
        validateOptionalWebhookSecret(webhookSecret, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid shipping connection credentials.", violations);
        }
    }

    private static void validateAccountAndPickup(
            String externalAccountId, String pickupLocationName, List<FieldViolation> violations) {
        String acct = externalAccountId == null ? "" : externalAccountId.trim();
        if (!SAFE_ACCOUNT_ID.matcher(acct).matches()
                || CONTROL_OR_BIDI.matcher(acct).find()) {
            violations.add(new FieldViolation(
                    "/externalAccountId", "externalAccountId format is invalid.", "INVALID_EXTERNAL_ACCOUNT_ID"));
        }
        String pickup = pickupLocationName == null ? "" : pickupLocationName.trim();
        if (pickup.isEmpty()
                || pickup.length() > 128
                || CONTROL_OR_BIDI.matcher(pickup).find()) {
            violations.add(new FieldViolation(
                    "/pickupLocationName", "pickupLocationName must be 1..128 characters.", "INVALID_PICKUP_LOCATION"));
        }
    }

    private static void validateEmailAndPassword(String apiEmail, String apiPassword, List<FieldViolation> violations) {
        String email = apiEmail == null ? "" : apiEmail.trim().toLowerCase(Locale.ROOT);
        if (!SAFE_EMAIL.matcher(email).matches()
                || email.length() > 128
                || CONTROL_OR_BIDI.matcher(email).find()) {
            violations.add(new FieldViolation("/apiEmail", "apiEmail must be a valid email address.", "INVALID_EMAIL"));
        }
        String password = apiPassword == null ? "" : apiPassword;
        if (password.isBlank()
                || password.length() < 8
                || password.length() > 128
                || CONTROL_OR_BIDI.matcher(password).find()) {
            violations.add(new FieldViolation(
                    "/apiPassword", "apiPassword must be 8..128 non-blank characters.", "INVALID_PASSWORD"));
        }
    }

    private static void validateOptionalWebhookSecret(String webhookSecret, List<FieldViolation> violations) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            return;
        }
        String wh = webhookSecret.trim();
        if (wh.length() < 12 || wh.length() > 128 || CONTROL_OR_BIDI.matcher(wh).find()) {
            violations.add(new FieldViolation(
                    "/webhookSecret",
                    "webhookSecret must be 12..128 characters when supplied.",
                    "INVALID_WEBHOOK_SECRET"));
        }
    }

    public static String maskEmail(String apiEmail) {
        String trimmed = Objects.requireNonNull(apiEmail, "apiEmail must not be null")
                .trim()
                .toLowerCase(Locale.ROOT);
        int at = trimmed.indexOf('@');
        if (at <= 0) {
            return "****";
        }
        String local = trimmed.substring(0, at);
        String domain = trimmed.substring(at + 1);
        String localPrefix = local.length() <= 2 ? local.substring(0, 1) : local.substring(0, 2);
        return localPrefix + "****@" + domain;
    }

    public CommerceOsException disabledException() {
        return CommerceOsException.of(ApiErrorCode.SHIPPING_CONNECTION_UNAVAILABLE, "Shipping connection is disabled.");
    }
}
