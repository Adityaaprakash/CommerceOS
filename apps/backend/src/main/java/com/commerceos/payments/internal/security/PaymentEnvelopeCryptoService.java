package com.commerceos.payments.internal.security;

import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.internal.security.MasterKeyProvider.ResolvedKek;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Envelope AES-256-GCM encryption service for merchant gateway credentials and webhook secrets.
 * Each encryption operation generates a fresh 256-bit DEK, wraps the DEK under a versioned KEK
 * with authenticated context AAD, and encrypts the credential payload with context AAD.
 */
@Service
public class PaymentEnvelopeCryptoService {

    private static final String FORMAT_PREFIX = "env:v1:";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int DEK_BYTES = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final MasterKeyProvider masterKeyProvider;
    private final ObjectMapper objectMapper;

    public PaymentEnvelopeCryptoService(MasterKeyProvider masterKeyProvider, ObjectMapper objectMapper) {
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
            PaymentMode mode,
            PaymentCredentialsPayload payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        try {
            byte[] jsonBytes =
                    objectMapper.writeValueAsBytes(new StoredCredentialJson(payload.keyId(), payload.keySecret()));
            try {
                return encryptBytes(tenantId, connectionId, credentialVersion, mode, SecretKind.CREDENTIALS, jsonBytes);
            } finally {
                Arrays.fill(jsonBytes, (byte) 0);
            }
        } catch (CommerceOsException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize credentials for envelope encryption", ex);
        }
    }

    public EnvelopeCiphertext encryptWebhookSecret(
            UUID tenantId, UUID connectionId, long credentialVersion, PaymentMode mode, String webhookSecret) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            return null;
        }
        byte[] bytes = webhookSecret.trim().getBytes(StandardCharsets.UTF_8);
        try {
            return encryptBytes(tenantId, connectionId, credentialVersion, mode, SecretKind.WEBHOOK_SECRET, bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    public PaymentCredentialsPayload decryptCredentials(
            UUID tenantId,
            UUID connectionId,
            long credentialVersion,
            PaymentMode mode,
            String encodedEnvelope,
            String encodedWebhookEnvelope) {
        return decryptCredentials(
                tenantId,
                connectionId,
                credentialVersion,
                credentialVersion,
                mode,
                encodedEnvelope,
                encodedWebhookEnvelope);
    }

    public PaymentCredentialsPayload decryptCredentials(
            UUID tenantId,
            UUID connectionId,
            long credentialVersion,
            long webhookSecretVersion,
            PaymentMode mode,
            String encodedEnvelope,
            String encodedWebhookEnvelope) {
        byte[] plainBytes =
                decryptBytes(tenantId, connectionId, credentialVersion, mode, SecretKind.CREDENTIALS, encodedEnvelope);
        try {
            StoredCredentialJson credJson = objectMapper.readValue(plainBytes, StoredCredentialJson.class);
            String webhookSecret = decryptWebhookSecretOrNull(
                    tenantId, connectionId, webhookSecretVersion, mode, encodedWebhookEnvelope);
            return new PaymentCredentialsPayload(credJson.keyId(), credJson.keySecret(), webhookSecret);
        } catch (CommerceOsException ex) {
            throw ex;
        } catch (Exception ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Stored payment credentials could not be parsed.");
        } finally {
            Arrays.fill(plainBytes, (byte) 0);
        }
    }

    public WebhookSecretsBundle decryptWebhookSecrets(
            UUID tenantId,
            UUID connectionId,
            PaymentMode mode,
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
            UUID tenantId, UUID webhookEventId, PaymentMode mode, String sanitizedJson) {
        Objects.requireNonNull(sanitizedJson, "sanitizedJson must not be null");
        byte[] bytes = sanitizedJson.getBytes(StandardCharsets.UTF_8);
        try {
            return encryptBytes(tenantId, webhookEventId, 1L, mode, SecretKind.WEBHOOK_PAYLOAD, bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    public String decryptWebhookPayload(UUID tenantId, UUID webhookEventId, PaymentMode mode, String encodedEnvelope) {
        byte[] plainBytes =
                decryptBytes(tenantId, webhookEventId, 1L, mode, SecretKind.WEBHOOK_PAYLOAD, encodedEnvelope);
        try {
            return new String(plainBytes, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(plainBytes, (byte) 0);
        }
    }

    private String decryptWebhookSecretOrNull(
            UUID tenantId, UUID connectionId, long secretVersion, PaymentMode mode, String encodedWebhookEnvelope) {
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
            UUID tenantId,
            UUID connectionId,
            long credentialVersion,
            PaymentMode mode,
            SecretKind kind,
            byte[] plaintext) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(kind, "kind must not be null");

        ResolvedKek kek = masterKeyProvider.activeKey();
        byte[] dekBytes = new byte[DEK_BYTES];
        byte[] dekIv = new byte[IV_LENGTH];
        byte[] dataIv = new byte[IV_LENGTH];
        SECURE_RANDOM.nextBytes(dekBytes);
        SECURE_RANDOM.nextBytes(dekIv);
        SECURE_RANDOM.nextBytes(dataIv);
        try {
            SecretKey dek = new SecretKeySpec(dekBytes, "AES");
            Cipher dataCipher = Cipher.getInstance(TRANSFORMATION);
            dataCipher.init(Cipher.ENCRYPT_MODE, dek, new GCMParameterSpec(TAG_BITS, dataIv));
            dataCipher.updateAAD(dataAad(tenantId, connectionId, credentialVersion, mode, kind));
            byte[] dataCiphertext = dataCipher.doFinal(plaintext);

            Cipher kekCipher = Cipher.getInstance(TRANSFORMATION);
            kekCipher.init(Cipher.ENCRYPT_MODE, kek.key(), new GCMParameterSpec(TAG_BITS, dekIv));
            kekCipher.updateAAD(dekAad(kek.keyId(), tenantId, connectionId, credentialVersion, mode, kind));
            byte[] wrappedDek = kekCipher.doFinal(dekBytes);

            String encoded = FORMAT_PREFIX
                    + kek.keyId()
                    + ":"
                    + Base64.getEncoder().encodeToString(dekIv)
                    + ":"
                    + Base64.getEncoder().encodeToString(wrappedDek)
                    + ":"
                    + Base64.getEncoder().encodeToString(dataIv)
                    + ":"
                    + Base64.getEncoder().encodeToString(dataCiphertext);
            return new EnvelopeCiphertext(encoded, kek.keyId());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Payment envelope encryption failed", ex);
        } finally {
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    public byte[] decryptBytes(
            UUID tenantId,
            UUID connectionId,
            long credentialVersion,
            PaymentMode mode,
            SecretKind kind,
            String encodedEnvelope) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(connectionId, "connectionId must not be null");
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        if (encodedEnvelope == null || !encodedEnvelope.startsWith(FORMAT_PREFIX)) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Payment credential envelope format is invalid.");
        }
        String remainder = encodedEnvelope.substring(FORMAT_PREFIX.length());
        String[] parts = remainder.split(":", 5);
        if (parts.length != 5) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Payment credential envelope is malformed.");
        }
        String kekId = parts[0];
        SecretKey kek = masterKeyProvider.resolveKeyById(kekId);
        byte[] dekBytes = null;
        try {
            byte[] dekIv = Base64.getDecoder().decode(parts[1]);
            byte[] wrappedDek = Base64.getDecoder().decode(parts[2]);
            byte[] dataIv = Base64.getDecoder().decode(parts[3]);
            byte[] dataCiphertext = Base64.getDecoder().decode(parts[4]);

            Cipher kekCipher = Cipher.getInstance(TRANSFORMATION);
            kekCipher.init(Cipher.DECRYPT_MODE, kek, new GCMParameterSpec(TAG_BITS, dekIv));
            kekCipher.updateAAD(dekAad(kekId, tenantId, connectionId, credentialVersion, mode, kind));
            dekBytes = kekCipher.doFinal(wrappedDek);

            SecretKey dek = new SecretKeySpec(dekBytes, "AES");
            Cipher dataCipher = Cipher.getInstance(TRANSFORMATION);
            dataCipher.init(Cipher.DECRYPT_MODE, dek, new GCMParameterSpec(TAG_BITS, dataIv));
            dataCipher.updateAAD(dataAad(tenantId, connectionId, credentialVersion, mode, kind));
            return dataCipher.doFinal(dataCiphertext);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Payment credentials could not be decrypted or verified.");
        } finally {
            if (dekBytes != null) {
                Arrays.fill(dekBytes, (byte) 0);
            }
        }
    }

    private static byte[] dataAad(
            UUID tenantId, UUID connectionId, long credentialVersion, PaymentMode mode, SecretKind kind) {
        return ("commerceos:pay:data:v1|"
                        + tenantId
                        + "|"
                        + connectionId
                        + "|"
                        + credentialVersion
                        + "|"
                        + mode.name()
                        + "|"
                        + kind.name())
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] dekAad(
            String kekId, UUID tenantId, UUID connectionId, long credentialVersion, PaymentMode mode, SecretKind kind) {
        return ("commerceos:pay:dek:v1|"
                        + kekId
                        + "|"
                        + tenantId
                        + "|"
                        + connectionId
                        + "|"
                        + credentialVersion
                        + "|"
                        + mode.name()
                        + "|"
                        + kind.name())
                .getBytes(StandardCharsets.UTF_8);
    }

    private record StoredCredentialJson(String keyId, String keySecret) {}
}
