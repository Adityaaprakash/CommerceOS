package com.commerceos.payments.application;

import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentConnectionStatus;
import com.commerceos.payments.domain.PaymentConnectionValidationStatus;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Merchant payment connection request/response contracts strictly redacting all key secrets,
 * webhook secrets, and encryption keys from serialization and {@code toString()}.
 */
public final class MerchantPaymentDtos {

    private MerchantPaymentDtos() {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ConfigurePaymentConnectionRequest(
            @NotNull(message = "provider is required.") PaymentProvider provider,
            @NotNull(message = "mode is required.") PaymentMode mode,

            @NotBlank(message = "externalAccountId is required.") @Size(min = 4, max = 128)
            String externalAccountId,

            @NotBlank(message = "keyId is required.") @Size(min = 8, max = 64)
            String keyId,

            @NotBlank(message = "keySecret is required.") @Size(min = 12, max = 128)
            String keySecret,

            @Size(max = 128) String webhookSecret) {

        @Override
        public String toString() {
            return "ConfigurePaymentConnectionRequest[provider="
                    + provider
                    + ", mode="
                    + mode
                    + ", externalAccountId="
                    + externalAccountId
                    + ", credentials=REDACTED]";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record UpdatePaymentConnectionStatusRequest(
            @NotNull(message = "status is required.") PaymentConnectionStatus status) {}

    public record PaymentConnectionView(
            UUID id,
            String connectionRef,
            PaymentProvider provider,
            PaymentMode mode,
            String externalAccountId,
            String keyIdMasked,
            boolean webhookSecretConfigured,
            String encryptionKeyId,
            long credentialVersion,
            PaymentConnectionStatus status,
            PaymentConnectionValidationStatus validationStatus,
            Instant lastValidatedAt,
            String lastValidationError,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        public static PaymentConnectionView fromDomain(PaymentConnection c) {
            return new PaymentConnectionView(
                    c.id(),
                    c.connectionRef(),
                    c.provider(),
                    c.mode(),
                    c.externalAccountId(),
                    c.keyIdMasked(),
                    c.encryptedWebhookSecret() != null
                            && !c.encryptedWebhookSecret().isBlank(),
                    c.encryptionKeyId(),
                    c.credentialVersion(),
                    c.status(),
                    c.validationStatus(),
                    c.lastValidatedAt(),
                    c.lastValidationError(),
                    c.version(),
                    c.createdAt(),
                    c.updatedAt());
        }
    }

    public record PaymentConnectionListResponse(List<PaymentConnectionView> connections) {}

    public record PaymentConnectionTestResponse(
            UUID id,
            String connectionRef,
            PaymentMode mode,
            PaymentConnectionValidationStatus validationStatus,
            Instant validatedAt,
            String safeSummary,
            long version) {}
}
