package com.commerceos.tenancy.internal.notification;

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
 * Default {@link StaffInvitationEmailPort} delegating strictly redacted metadata to {@link EmailProviderPort}.
 * Fails closed in {@code prod} if no real provider confirming delivery is configured.
 */
@Component
public class DefaultStaffInvitationEmailAdapter implements StaffInvitationEmailPort {

    private final ObjectProvider<EmailProviderPort> emailProvider;
    private final Environment environment;

    public DefaultStaffInvitationEmailAdapter(
            ObjectProvider<EmailProviderPort> emailProvider, Environment environment) {
        this.emailProvider = Objects.requireNonNull(emailProvider, "emailProvider must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public boolean dispatchInvitation(StaffInvitationEmail message) {
        Objects.requireNonNull(message, "message must not be null");
        EmailProviderPort provider = emailProvider.getIfAvailable();
        boolean prod = Arrays.asList(environment.getActiveProfiles()).contains("prod");
        if (provider == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Transactional email provider is unavailable.");
        }
        EmailDispatchResult result = provider.send(new EmailDispatchRequest(
                "merchant.staff-invitation",
                message.recipientEmail(),
                null,
                message.correlationId(),
                Map.of(
                        "tenantSlug", message.tenantSlug(),
                        "role", message.systemRole().name(),
                        "expiresAt", message.expiresAt().toString())));
        if (prod && !result.delivered()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Staff invitation email delivery could not be completed.");
        }
        return result.delivered();
    }
}
