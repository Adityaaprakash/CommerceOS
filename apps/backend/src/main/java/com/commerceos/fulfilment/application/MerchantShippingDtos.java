package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.domain.ShippingConnection;
import com.commerceos.fulfilment.domain.ShippingConnectionStatus;
import com.commerceos.fulfilment.domain.ShippingConnectionValidationStatus;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Merchant shipping connection request/response contracts strictly redacting API passwords,
 * raw email secrets, webhook secrets, and encryption keys from serialization and {@code toString()}.
 */
public final class MerchantShippingDtos {

    private MerchantShippingDtos() {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ConfigureShippingConnectionRequest(
            @NotNull(message = "provider is required.") ShippingProvider provider,
            @NotNull(message = "mode is required.") ShippingMode mode,

            @NotBlank(message = "externalAccountId is required.") @Size(min = 2, max = 128)
            String externalAccountId,

            @NotBlank(message = "pickupLocationName is required.") @Size(min = 1, max = 128)
            String pickupLocationName,

            @NotBlank(message = "apiEmail is required.") @Size(min = 5, max = 128)
            String apiEmail,

            @NotBlank(message = "apiPassword is required.") @Size(min = 8, max = 128)
            String apiPassword,

            @Size(max = 128) String webhookSecret) {

        @Override
        public String toString() {
            return "ConfigureShippingConnectionRequest[provider="
                    + provider
                    + ", mode="
                    + mode
                    + ", externalAccountId="
                    + externalAccountId
                    + ", pickupLocationName="
                    + pickupLocationName
                    + ", credentials=REDACTED]";
        }
    }

    public record ShippingConnectionView(
            UUID id,
            String connectionRef,
            ShippingProvider provider,
            ShippingMode mode,
            String externalAccountId,
            String pickupLocationName,
            String emailMasked,
            boolean webhookSecretConfigured,
            String encryptionKeyId,
            long credentialVersion,
            ShippingConnectionStatus status,
            ShippingConnectionValidationStatus validationStatus,
            Instant lastValidatedAt,
            String lastValidationError,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        public static ShippingConnectionView fromDomain(ShippingConnection c) {
            return new ShippingConnectionView(
                    c.id(),
                    c.connectionRef(),
                    c.provider(),
                    c.mode(),
                    c.externalAccountId(),
                    c.pickupLocationName(),
                    c.emailMasked(),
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

    public record ShippingConnectionListResponse(List<ShippingConnectionView> connections) {}

    public record ShippingConnectionTestResponse(
            UUID id,
            String connectionRef,
            ShippingMode mode,
            ShippingConnectionValidationStatus validationStatus,
            Instant validatedAt,
            String message,
            long version) {}
}
