package com.commerceos.shared.security;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Reusable AES-256-GCM envelope encryption primitive binding both the wrapped per-record DEK
 * and ciphertext to caller-supplied context AAD strings.
 */
public final class EnvelopeAesGcmCodec {

    private static final String FORMAT_PREFIX = "env:v1:";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int AES_256_BYTES = 32;
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private EnvelopeAesGcmCodec() {}

    @FunctionalInterface
    public interface KekResolver {
        SecretKey resolveById(String keyId);
    }

    public static byte[] validateAes256Base64Key(String rawKey, String propertyName) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new IllegalStateException("Missing required AES-256 base64 key: " + propertyName);
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(rawKey.trim());
            if (decoded.length != AES_256_BYTES) {
                throw new IllegalStateException(
                        propertyName + " must decode to 32 bytes (256 bits), got " + decoded.length);
            }
            return decoded;
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(propertyName + " must be valid base64", ex);
        }
    }

    public static String encrypt(SecretKey kek, String kekId, byte[] dekAad, byte[] dataAad, byte[] plaintext) {
        Objects.requireNonNull(kek, "kek must not be null");
        if (kekId == null || kekId.isBlank() || kekId.contains(":")) {
            throw new IllegalArgumentException("kekId must be non-blank and must not contain ':'");
        }
        Objects.requireNonNull(dekAad, "dekAad must not be null");
        Objects.requireNonNull(dataAad, "dataAad must not be null");
        Objects.requireNonNull(plaintext, "plaintext must not be null");

        byte[] dekBytes = new byte[AES_256_BYTES];
        byte[] dekIv = new byte[IV_LENGTH];
        byte[] dataIv = new byte[IV_LENGTH];
        SECURE_RANDOM.nextBytes(dekBytes);
        SECURE_RANDOM.nextBytes(dekIv);
        SECURE_RANDOM.nextBytes(dataIv);
        try {
            SecretKey dek = new SecretKeySpec(dekBytes, "AES");
            Cipher dataCipher = Cipher.getInstance(TRANSFORMATION);
            dataCipher.init(Cipher.ENCRYPT_MODE, dek, new GCMParameterSpec(TAG_BITS, dataIv));
            dataCipher.updateAAD(dataAad);
            byte[] dataCiphertext = dataCipher.doFinal(plaintext);

            Cipher kekCipher = Cipher.getInstance(TRANSFORMATION);
            kekCipher.init(Cipher.ENCRYPT_MODE, kek, new GCMParameterSpec(TAG_BITS, dekIv));
            kekCipher.updateAAD(dekAad);
            byte[] wrappedDek = kekCipher.doFinal(dekBytes);

            return FORMAT_PREFIX
                    + kekId.trim()
                    + ":"
                    + Base64.getEncoder().encodeToString(dekIv)
                    + ":"
                    + Base64.getEncoder().encodeToString(wrappedDek)
                    + ":"
                    + Base64.getEncoder().encodeToString(dataIv)
                    + ":"
                    + Base64.getEncoder().encodeToString(dataCiphertext);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Envelope AES-GCM encryption failed", ex);
        } finally {
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    public static byte[] decrypt(KekResolver kekResolver, String encodedEnvelope, AadBuilder aadBuilder) {
        Objects.requireNonNull(kekResolver, "kekResolver must not be null");
        Objects.requireNonNull(aadBuilder, "aadBuilder must not be null");
        if (encodedEnvelope == null || !encodedEnvelope.startsWith(FORMAT_PREFIX)) {
            throw new IllegalArgumentException("Envelope ciphertext format is invalid");
        }
        String remainder = encodedEnvelope.substring(FORMAT_PREFIX.length());
        String[] parts = remainder.split(":", 5);
        if (parts.length != 5) {
            throw new IllegalArgumentException("Envelope ciphertext structure is malformed");
        }
        String kekId = parts[0];
        SecretKey kek = kekResolver.resolveById(kekId);
        byte[] dekBytes = null;
        try {
            byte[] dekIv = Base64.getDecoder().decode(parts[1]);
            byte[] wrappedDek = Base64.getDecoder().decode(parts[2]);
            byte[] dataIv = Base64.getDecoder().decode(parts[3]);
            byte[] dataCiphertext = Base64.getDecoder().decode(parts[4]);

            Cipher kekCipher = Cipher.getInstance(TRANSFORMATION);
            kekCipher.init(Cipher.DECRYPT_MODE, kek, new GCMParameterSpec(TAG_BITS, dekIv));
            kekCipher.updateAAD(aadBuilder.buildDekAad(kekId));
            dekBytes = kekCipher.doFinal(wrappedDek);

            SecretKey dek = new SecretKeySpec(dekBytes, "AES");
            Cipher dataCipher = Cipher.getInstance(TRANSFORMATION);
            dataCipher.init(Cipher.DECRYPT_MODE, dek, new GCMParameterSpec(TAG_BITS, dataIv));
            dataCipher.updateAAD(aadBuilder.buildDataAad());
            return dataCipher.doFinal(dataCiphertext);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("Envelope ciphertext decryption or verification failed", ex);
        } finally {
            if (dekBytes != null) {
                Arrays.fill(dekBytes, (byte) 0);
            }
        }
    }

    public interface AadBuilder {
        byte[] buildDekAad(String kekId);

        byte[] buildDataAad();
    }
}
