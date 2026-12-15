package com.commerceos.platformops.internal.notification;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Derives PII-minimized logical recipient identities ({@code recipient_ref}), masked display hints,
 * and canonical deduplication keys so {@code notification_logs} never persist raw shopper email
 * addresses and repeated/concurrent/replayed events resolve to a single logical notification.
 */
@Component
public class NotificationIdentityPolicy {

    private static final byte[] NON_PROD_FALLBACK_KEY =
            "commerceos-nonprod-notification-hmac-key-01".getBytes(StandardCharsets.UTF_8);

    private final byte[] hmacKey;

    public NotificationIdentityPolicy(NotificationProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        String configured = properties.recipientHmacKey();
        if (configured != null && !configured.isBlank()) {
            this.hmacKey = NotificationStartupValidator.validateBase64Key(
                    configured, "commerceos.notifications.recipient-hmac-key");
        } else {
            this.hmacKey = NON_PROD_FALLBACK_KEY;
        }
    }

    public RecipientIdentity deriveEmailRecipient(UUID tenantId, String normalizedOrRawEmail) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (normalizedOrRawEmail == null || normalizedOrRawEmail.isBlank()) {
            throw new IllegalArgumentException("recipient email must not be blank");
        }
        String normalized = normalizedOrRawEmail.trim().toLowerCase(Locale.ROOT);
        String ref = "email-hmac:" + hmacSha256Hex("notif-recipient:v1:" + tenantId + ":" + normalized);
        String hint = maskEmail(normalized);
        return new RecipientIdentity(ref, hint);
    }

    public RecipientIdentity deriveTokenizedActorRef(String rawRecipientRef) {
        String cleaned = SafeMetadataSanitizer.sanitizeSummary(rawRecipientRef, 128);
        if (cleaned.contains("@")) {
            return new RecipientIdentity(
                    "ref-hmac:" + hmacSha256Hex("notif-ref:v1:" + cleaned.toLowerCase(Locale.ROOT)),
                    maskEmail(cleaned));
        }
        return new RecipientIdentity(cleaned, cleaned.length() > 6 ? cleaned.substring(0, 4) + "***" : "***");
    }

    public String buildDedupKey(
            NotificationTemplateKey templateKey,
            String logicalAggregateType,
            String logicalAggregateId,
            String recipientRef) {
        Objects.requireNonNull(templateKey, "templateKey must not be null");
        Objects.requireNonNull(logicalAggregateType, "logicalAggregateType must not be null");
        Objects.requireNonNull(logicalAggregateId, "logicalAggregateId must not be null");
        Objects.requireNonNull(recipientRef, "recipientRef must not be null");
        String rawKey = templateKey.key() + ":" + logicalAggregateType + ":" + logicalAggregateId + ":" + recipientRef;
        if (rawKey.length() <= 190) {
            return rawKey;
        }
        return templateKey.key() + ":sha256:" + sha256Hex(rawKey);
    }

    public String buildProviderIdempotencyKey(UUID tenantId, UUID notificationId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(notificationId, "notificationId must not be null");
        return "cos-notif:" + tenantId + ":" + notificationId;
    }

    static String maskEmail(String email) {
        if (email == null || email.isBlank()) {
            return "***";
        }
        String sanitized = SafeMetadataSanitizer.sanitizeSummary(email, 128);
        int at = sanitized.indexOf('@');
        if (at > 0 && at < sanitized.length() - 1) {
            return sanitized.charAt(0) + "***@" + sanitized.substring(at + 1);
        }
        return "***";
    }

    private String hmacSha256Hex(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute notification recipient HMAC", ex);
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute SHA-256", ex);
        }
    }

    public record RecipientIdentity(String recipientRef, String maskedHint) {}
}
