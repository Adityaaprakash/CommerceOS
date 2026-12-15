package com.commerceos.platformops.internal.notification;

import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Validates centralized notification configuration at startup and fails closed in {@code prod}
 * when the verified platform sender or recipient HMAC key is missing, unverified, or unsafe.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(NotificationProperties.class)
public class NotificationStartupValidator implements InitializingBean {

    private static final int MIN_HMAC_KEY_BYTES = 32;
    private static final Pattern STRICT_EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$");

    private final NotificationProperties properties;
    private final Environment environment;

    public NotificationStartupValidator(NotificationProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        validateWorkerBounds(properties.worker());
        validateEmailAddressOrThrow(properties.sender().fromAddress(), "commerceos.notifications.sender.from-address");
        rejectControlChars(properties.sender().fromName(), "commerceos.notifications.sender.from-name");
        if (hasText(properties.recipientHmacKey())) {
            validateBase64Key(properties.recipientHmacKey(), "commerceos.notifications.recipient-hmac-key");
        }
        if (isProdProfileActive()) {
            validateProductionInvariants();
        }
    }

    private void validateProductionInvariants() {
        validateBase64Key(properties.recipientHmacKey(), "commerceos.notifications.recipient-hmac-key");
        if (!properties.sender().verified()) {
            throw new IllegalStateException(
                    "Production profile requires a verified platform sender (commerceos.notifications.sender.verified=true)");
        }
        String normalizedFrom = properties.sender().fromAddress().trim().toLowerCase(Locale.ROOT);
        if (normalizedFrom.endsWith(".example")
                || normalizedFrom.endsWith(".test")
                || normalizedFrom.endsWith(".local")) {
            throw new IllegalStateException("Production profile forbids reserved non-routable platform sender domain");
        }
    }

    private static void validateWorkerBounds(NotificationProperties.WorkerDeliveryProperties worker) {
        if (worker.baseRetrySeconds() < 1L || worker.maxRetrySeconds() < worker.baseRetrySeconds()) {
            throw new IllegalStateException(
                    "Notification retry bounds must satisfy 1 <= baseRetrySeconds <= maxRetrySeconds");
        }
        if (worker.maxAttempts() < 1 || worker.maxAttempts() > 20) {
            throw new IllegalStateException("commerceos.notifications.worker.max-attempts must be between 1 and 20");
        }
        if (worker.leaseSeconds() < 5L) {
            throw new IllegalStateException("commerceos.notifications.worker.lease-seconds must be >= 5");
        }
    }

    private boolean isProdProfileActive() {
        return Arrays.asList(environment.getActiveProfiles()).contains("prod");
    }

    static void validateEmailAddressOrThrow(String raw, String propertyName) {
        if (!hasText(raw)) {
            throw new IllegalStateException("Missing required email address: " + propertyName);
        }
        rejectControlChars(raw, propertyName);
        String trimmed = raw.trim();
        if (trimmed.length() > 320 || !STRICT_EMAIL_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalStateException("Invalid email syntax for " + propertyName);
        }
    }

    static void rejectControlChars(String value, String fieldName) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\0' || ch == '<' || ch == '>') {
                throw new IllegalStateException(fieldName + " contains forbidden control or header characters");
            }
        }
    }

    static byte[] validateBase64Key(String encodedKey, String propertyName) {
        if (!hasText(encodedKey)) {
            throw new IllegalStateException("Missing required key: " + propertyName);
        }
        final byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encodedKey.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid Base64 key configured for " + propertyName, ex);
        }
        if (decoded.length < MIN_HMAC_KEY_BYTES) {
            throw new IllegalStateException(
                    propertyName + " must decode to at least " + MIN_HMAC_KEY_BYTES + " bytes (256 bits)");
        }
        return decoded;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
