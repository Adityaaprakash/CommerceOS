package com.commerceos.identity.internal.notification;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailProviderPort;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Default {@link AuthEmailDeliveryPort} delegating strictly redacted metadata to {@link EmailProviderPort}.
 * Never logs raw tokens or action links; fails closed in {@code prod} if no real provider
 * confirming delivery is registered.
 */
@Component
public class DefaultAuthEmailDeliveryAdapter implements AuthEmailDeliveryPort {

    private final ObjectProvider<EmailProviderPort> emailProvider;
    private final Environment environment;

    public DefaultAuthEmailDeliveryAdapter(ObjectProvider<EmailProviderPort> emailProvider, Environment environment) {
        this.emailProvider = Objects.requireNonNull(emailProvider, "emailProvider must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void assertDeliveryReady() {
        EmailProviderPort provider = emailProvider.getIfAvailable();
        if (provider == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Transactional email provider is unavailable.");
        }
    }

    @Override
    public boolean dispatchAuthEmail(AuthEmailMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        EmailProviderPort provider = emailProvider.getIfAvailable();
        boolean prod = Arrays.asList(environment.getActiveProfiles()).contains("prod");
        if (provider == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Transactional email provider is unavailable.");
        }

        String templateKey = message.template() == Template.VERIFY_EMAIL ? "auth.verify-email" : "auth.password-reset";
        EmailDispatchResult result = provider.send(new EmailDispatchRequest(
                templateKey,
                message.recipientEmail(),
                null,
                message.correlationId(),
                Map.of(
                        "audience", message.audience().name(),
                        "expiresAt", message.expiresAt().toString())));

        if (prod && !result.delivered()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Transactional email delivery could not be completed.");
        }
        return result.delivered();
    }
}
