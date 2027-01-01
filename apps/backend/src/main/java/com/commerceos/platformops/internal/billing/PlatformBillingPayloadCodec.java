package com.commerceos.platformops.internal.billing;

import com.commerceos.shared.security.EnvelopeAesGcmCodec;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Envelope encryption codec for sanitized platform billing webhook payloads using
 * {@code commerceos.billing.master-encryption-key} and {@link EnvelopeAesGcmCodec}.
 * When no master key is configured in non-production environments (production startup fails
 * closed without a key), stores minimized non-PII JSON explicitly tagged as plaintext.
 */
@Component
public class PlatformBillingPayloadCodec {

    public static final String PLAINTEXT_KEY_ID = "plaintext-minimized";

    private final PlatformBillingProperties properties;

    public PlatformBillingPayloadCodec(PlatformBillingProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    public record EncodedPayload(String storedPayload, String keyId) {}

    public EncodedPayload encode(UUID eventRowId, String provider, String environment, String sanitizedJson) {
        Objects.requireNonNull(eventRowId, "eventRowId must not be null");
        Objects.requireNonNull(sanitizedJson, "sanitizedJson must not be null");
        String masterKey = properties.masterEncryptionKey();
        if (masterKey == null || masterKey.isBlank()) {
            return new EncodedPayload(sanitizedJson, PLAINTEXT_KEY_ID);
        }
        String keyId = properties.activeKekId();
        SecretKey kek = toSecretKey(masterKey, "commerceos.billing.master-encryption-key");
        byte[] dekAad = buildDekAad(keyId, provider, environment, eventRowId);
        byte[] dataAad = buildDataAad(provider, environment, eventRowId);
        String ciphertext = EnvelopeAesGcmCodec.encrypt(
                kek, keyId, dekAad, dataAad, sanitizedJson.getBytes(StandardCharsets.UTF_8));
        return new EncodedPayload(ciphertext, keyId);
    }

    public String decode(UUID eventRowId, String provider, String environment, String storedPayload, String keyId) {
        Objects.requireNonNull(eventRowId, "eventRowId must not be null");
        if (storedPayload == null || storedPayload.isBlank()) {
            return "{}";
        }
        if (PLAINTEXT_KEY_ID.equals(keyId)) {
            return storedPayload;
        }
        byte[] plaintext =
                EnvelopeAesGcmCodec.decrypt(this::resolveKek, storedPayload, new EnvelopeAesGcmCodec.AadBuilder() {
                    @Override
                    public byte[] buildDekAad(String kekId) {
                        return PlatformBillingPayloadCodec.buildDekAad(kekId, provider, environment, eventRowId);
                    }

                    @Override
                    public byte[] buildDataAad() {
                        return PlatformBillingPayloadCodec.buildDataAad(provider, environment, eventRowId);
                    }
                });
        return new String(plaintext, StandardCharsets.UTF_8);
    }

    private SecretKey resolveKek(String kekId) {
        if (properties.activeKekId().equals(kekId)
                && properties.masterEncryptionKey() != null
                && !properties.masterEncryptionKey().isBlank()) {
            return toSecretKey(properties.masterEncryptionKey(), "commerceos.billing.master-encryption-key");
        }
        Map<String, String> previous = properties.previousMasterKeys();
        String prevKey = previous.get(kekId);
        if (prevKey != null && !prevKey.isBlank()) {
            return toSecretKey(prevKey, "commerceos.billing.previous-master-keys." + kekId);
        }
        throw new IllegalArgumentException("Unknown platform billing KEK id: " + kekId);
    }

    private static SecretKey toSecretKey(String base64Key, String propName) {
        byte[] bytes = EnvelopeAesGcmCodec.validateAes256Base64Key(base64Key, propName);
        return new SecretKeySpec(bytes, "AES");
    }

    private static byte[] buildDekAad(String kekId, String provider, String environment, UUID eventRowId) {
        return ("platform-webhook-dek|" + kekId + "|" + provider + "|" + environment + "|" + eventRowId)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] buildDataAad(String provider, String environment, UUID eventRowId) {
        return ("platform-webhook-data|" + provider + "|" + environment + "|" + eventRowId)
                .getBytes(StandardCharsets.UTF_8);
    }
}
