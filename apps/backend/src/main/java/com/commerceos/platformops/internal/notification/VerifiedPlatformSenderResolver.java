package com.commerceos.platformops.internal.notification;

import com.commerceos.shared.notification.EmailDeliveryException;
import com.commerceos.shared.notification.EmailFailureClassification;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Authoritative resolver for the {@code platformops}-owned verified email sender identity.
 * Guarantees that merchant-controlled display names or support emails can never override the
 * platform {@code From} address, and fails closed in {@code prod} if sender verification is absent.
 */
@Component
public class VerifiedPlatformSenderResolver {

    private static final int MAX_FROM_NAME_LENGTH = 80;

    private final NotificationProperties properties;
    private final Environment environment;

    public VerifiedPlatformSenderResolver(NotificationProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    public VerifiedSender resolveVerifiedFrom(String optionalMerchantOverrideAttempt) {
        NotificationProperties.SenderProperties sender = properties.sender();
        boolean prod = Arrays.asList(environment.getActiveProfiles()).contains("prod");

        String fromAddress = normalizeStrictEmail(sender.fromAddress());
        if (fromAddress == null) {
            throw new EmailDeliveryException(
                    EmailFailureClassification.PERMANENT,
                    "PLATFORM_SENDER_INVALID",
                    "Platform verified sender address is missing or invalid.");
        }
        if (prod && (!sender.verified() || isReservedDomain(fromAddress))) {
            throw new EmailDeliveryException(
                    EmailFailureClassification.PERMANENT,
                    "PLATFORM_SENDER_UNVERIFIED",
                    "Production email delivery requires a verified platform sender domain.");
        }
        if (optionalMerchantOverrideAttempt != null
                && !optionalMerchantOverrideAttempt.isBlank()
                && !optionalMerchantOverrideAttempt.trim().equalsIgnoreCase(fromAddress)) {
            throw new EmailDeliveryException(
                    EmailFailureClassification.PERMANENT,
                    "SENDER_OVERRIDE_FORBIDDEN",
                    "Tenant-supplied values cannot override the verified platform From address.");
        }

        String fromName = sanitizeDisplayName(sender.fromName());
        return new VerifiedSender(fromAddress, fromName, sender.verified());
    }

    public VerifiedSender resolveVerifiedFrom() {
        return resolveVerifiedFrom(null);
    }

    public record VerifiedSender(String fromAddress, String fromName, boolean verified) {}

    private static String normalizeStrictEmail(String raw) {
        if (raw == null || raw.isBlank() || containsControlOrAngle(raw)) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.length() > 320
                || !trimmed.matches("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$")) {
            return null;
        }
        return trimmed;
    }

    private static boolean isReservedDomain(String normalizedEmail) {
        return normalizedEmail.endsWith(".example")
                || normalizedEmail.endsWith(".test")
                || normalizedEmail.endsWith(".local");
    }

    private static String sanitizeDisplayName(String raw) {
        if (raw == null || raw.isBlank() || containsControlOrAngle(raw)) {
            return "CommerceOS";
        }
        String trimmed = raw.trim();
        return trimmed.length() > MAX_FROM_NAME_LENGTH ? trimmed.substring(0, MAX_FROM_NAME_LENGTH) : trimmed;
    }

    private static boolean containsControlOrAngle(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\0' || ch == '<' || ch == '>' || Character.isISOControl(ch)) {
                return true;
            }
        }
        return false;
    }
}
