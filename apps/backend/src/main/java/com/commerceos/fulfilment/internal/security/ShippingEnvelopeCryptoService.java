package com.commerceos.fulfilment.internal.security;

import com.commerceos.fulfilment.domain.ShippingCredentialsPayload;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.internal.security.ShippingMasterKeyProvider.ResolvedKek;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.EnvelopeAesGcmCodec;
import com.commerceos.shared.security.EnvelopeAesGcmCodec.AadBuilder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Envelope AES-256-GCM encryption service for merchant shipping API credentials, webhook
 * secrets, and retained raw webhook payloads using strict shipping context AAD domain separation.
 */
@Service
public class ShippingEnvelopeCryptoService {

    private final ShippingMasterKeyProvider masterKeyProvider;
    private final ObjectMapper objectMapper;

    public ShippingEnvelopeCryptoService(ShippingMasterKeyProvider masterKeyProvider, ObjectMapper objectMapper) {
        this.masterKeyProvider = Objects.requireNonNull(masterKeyProvider, "masterKeyProvider must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public record EnvelopeCiphertext(String ciphertext, String encryptionKeyId) {}

    public record WebhookSecretCandidate(String secret, long secretVersion) {}

    public record WebhookSecretsBundle(WebhookSecretCandidate active, WebhookSecretCandidate previous) {}

    public enum SecretKind {
        CREDENTIALS,
        WEBHOOK_SECRET,
        WEBHOOK_PAYLOAD
    }

    public EnvelopeCiphertext encryptCredentials(
            UUID tenantId,
            UUID connectionId,
            long credentialVersion,
            ShippingMode mode,
            ShippingCredentialsPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        try {
            byte[] jsonBytes = objectMapper.writeValueAsBytes(
                    new StoredShippingCredentialJson(payload.apiEmail(), payload.apiPassword()));
            try {
                return encryptBytes(tenantId, connectionId, credentialVersion, mode, SecretKind.CREDENTIALS, jsonBytes);
            } finally {
                Arrays.fill(jsonBytes, (byte) 0);
            }
        } catch (CommerceOsException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize shipping credentials for envelope encryption", ex);
        }
    }

    public EnvelopeCiphertext encryptWebhookSecret(
            UUID tenantId, UUID connectionId, long secretVersion, ShippingMode mode, String webhookSecret) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            return null;
        }
        byte[] bytes = webhookSecret.trim().getBytes(StandardCharsets.UTF_8);
        try {
            return encryptBytes(tenantId, connectionId, secretVersion, mode, SecretKind.WEBHOOK_SECRET, bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    public ShippingCredentialsPayload decryptCredentials(
            UUID tenantId,
            UUID connectionId,
            long credentialVersion,
            long webhookSecretVersion,
            ShippingMode mode,
            String encodedEnvelope,
            String encodedWebhookEnvelope) {
        byte[] plainBytes =
                decryptBytes(tenantId, connectionId, credentialVersion, mode, SecretKind.CREDENTIALS, encodedEnvelope);
        try {
            StoredShippingCredentialJson credJson =
                    objectMapper.readValue(plainBytes, StoredShippingCredentialJson.class);
            String webhookSecret = decryptWebhookSecretOrNull(
                    tenantId, connectionId, webhookSecretVersion, mode, encodedWebhookEnvelope);
            return new ShippingCredentialsPayload(credJson.apiEmail(), credJson.apiPassword(), webhookSecret);
        } catch (CommerceOsException ex) {
            throw ex;
        } catch (Exception ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Stored shipping credentials could not be parsed.");
        } finally {
            Arrays.fill(plainBytes, (byte) 0);
        }
    }

    public WebhookSecretsBundle decryptWebhookSecrets(
            UUID tenantId,
            UUID connectionId,
            ShippingMode mode,
            String encodedActive,
            long activeVersion,
            String encodedPrevious,
            Long previousVersion) {
        WebhookSecretCandidate active = null;
        if (encodedActive != null && !encodedActive.isBlank()) {
            String plain = decryptWebhookSecretOrNull(tenantId, connectionId, activeVersion, mode, encodedActive);
            if (plain != null && !plain.isBlank()) {
                active = new WebhookSecretCandidate(plain, activeVersion);
            }
        }
        WebhookSecretCandidate previous = null;
        if (encodedPrevious != null && !encodedPrevious.isBlank() && previousVersion != null) {
            String plainPrev =
                    decryptWebhookSecretOrNull(tenantId, connectionId, previousVersion, mode, encodedPrevious);
            if (plainPrev != null && !plainPrev.isBlank()) {
                previous = new WebhookSecretCandidate(plainPrev, previousVersion);
            }
        }
        return new WebhookSecretsBundle(active, previous);
    }

    public EnvelopeCiphertext encryptWebhookPayload(
            UUID tenantId, UUID webhookEventId, ShippingMode mode, String sanitizedJson) {
        Objects.requireNonNull(sanitizedJson, "sanitizedJson must not be null");
        byte[] bytes = sanitizedJson.getBytes(StandardCharsets.UTF_8);
        try {
            return encryptBytes(tenantId, webhookEventId, 1L, mode, SecretKind.WEBHOOK_PAYLOAD, bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    public String decryptWebhookPayload(UUID tenantId, UUID webhookEventId, ShippingMode mode, String encodedEnvelope) {
        if (encodedEnvelope == null || encodedEnvelope.isBlank()) {
            return null;
        }
        byte[] bytes = decryptBytes(tenantId, webhookEventId, 1L, mode, SecretKind.WEBHOOK_PAYLOAD, encodedEnvelope);
        try {
            return new String(bytes, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private String decryptWebhookSecretOrNull(
            UUID tenantId, UUID connectionId, long secretVersion, ShippingMode mode, String encodedWebhookEnvelope) {
        if (encodedWebhookEnvelope == null || encodedWebhookEnvelope.isBlank()) {
            return null;
        }
        byte[] wsBytes = decryptBytes(
                tenantId, connectionId, secretVersion, mode, SecretKind.WEBHOOK_SECRET, encodedWebhookEnvelope);
        try {
            return new String(wsBytes, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(wsBytes, (byte) 0);
        }
    }

    private EnvelopeCiphertext encryptBytes(
            UUID tenantId, UUID connectionId, long version, ShippingMode mode, SecretKind kind, byte[] plaintext) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        ResolvedKek kek = masterKeyProvider.activeKey();
        String encoded = EnvelopeAesGcmCodec.encrypt(
                kek.key(),
                kek.keyId(),
                dekAad(kek.keyId(), tenantId, connectionId, version, mode, kind),
                dataAad(tenantId, connectionId, version, mode, kind),
                plaintext);
        return new EnvelopeCiphertext(encoded, kek.keyId());
    }

    public byte[] decryptBytes(
            UUID tenantId,
            UUID connectionId,
            long version,
            ShippingMode mode,
            SecretKind kind,
            String encodedEnvelope) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        try {
            return EnvelopeAesGcmCodec.decrypt(masterKeyProvider::resolveKeyById, encodedEnvelope, new AadBuilder() {
                @Override
                public byte[] buildDekAad(String kekId) {
                    return dekAad(kekId, tenantId, connectionId, version, mode, kind);
                }

                @Override
                public byte[] buildDataAad() {
                    return dataAad(tenantId, connectionId, version, mode, kind);
                }
            });
        } catch (CommerceOsException ex) {
            throw ex;
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Shipping credentials could not be decrypted or verified.");
        }
    }

    private static byte[] dataAad(UUID tenantId, UUID connectionId, long version, ShippingMode mode, SecretKind kind) {
        return ("commerceos:ship:data:v1|"
                        + tenantId
                        + "|"
                        + connectionId
                        + "|"
                        + version
                        + "|"
                        + mode.name()
                        + "|"
                        + kind.name())
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] dekAad(
            String kekId, UUID tenantId, UUID connectionId, long version, ShippingMode mode, SecretKind kind) {
        return ("commerceos:ship:dek:v1|"
                        + kekId
                        + "|"
                        + tenantId
                        + "|"
                        + connectionId
                        + "|"
                        + version
                        + "|"
                        + mode.name()
                        + "|"
                        + kind.name())
                .getBytes(StandardCharsets.UTF_8);
    }

    private record StoredShippingCredentialJson(String apiEmail, String apiPassword) {}
}
