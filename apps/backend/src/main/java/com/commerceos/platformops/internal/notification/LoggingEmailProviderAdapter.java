package com.commerceos.platformops.internal.notification;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailProviderPort;
import java.time.Clock;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Non-production development email adapter. Logs only template identifiers and redacted recipient
 * hints and explicitly reports {@code delivered = false} so callers never mistake dev logging for
 * real email delivery. Disabled in {@code prod} and non-dev profiles.
 */
@Component
@Profile({"local & !prod", "test & !prod"})
public class LoggingEmailProviderAdapter implements EmailProviderPort {

    private static final Logger log = LoggerFactory.getLogger(LoggingEmailProviderAdapter.class);
    private static final String PROVIDER_NAME = "logging-dev-noop";

    private final Clock clock;

    public LoggingEmailProviderAdapter(Clock clock, Environment environment) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Objects.requireNonNull(environment, "environment must not be null");
        if (Arrays.asList(environment.getActiveProfiles()).contains("prod")) {
            throw new IllegalStateException(
                    "LoggingEmailProviderAdapter cannot be initialized when the 'prod' profile is active");
        }
    }

    @Override
    public EmailDispatchResult send(EmailDispatchRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        String messageId = "dev-noop-" + UUID.randomUUID();
        String safeTemplate = SafeMetadataSanitizer.sanitizeSummary(request.templateKey(), 80);
        String maskedRecipient = maskRecipient(request.recipientRef());
        String safeCorrelation =
                request.correlationId() == null
                        ? "none"
                        : SafeMetadataSanitizer.sanitizeSummary(request.correlationId(), 64);

        log.info(
                "Dev email dispatch simulated (not delivered): provider={} messageId={} templateKey={} recipient={} variableCount={} correlationId={}",
                PROVIDER_NAME,
                messageId,
                safeTemplate,
                maskedRecipient,
                request.safeVariables().size(),
                safeCorrelation);

        return new EmailDispatchResult(messageId, PROVIDER_NAME, clock.instant(), false);
    }

    static String maskRecipient(String recipientRef) {
        if (recipientRef == null || recipientRef.isBlank()) {
            return "***";
        }
        String sanitized = SafeMetadataSanitizer.sanitizeSummary(recipientRef, 128);
        int atIndex = sanitized.indexOf('@');
        if (atIndex > 0 && atIndex < sanitized.length() - 1) {
            return sanitized.charAt(0) + "***@" + sanitized.substring(atIndex + 1);
        }
        return sanitized.length() <= 3 ? "***" : sanitized.substring(0, 3) + "***";
    }
}
