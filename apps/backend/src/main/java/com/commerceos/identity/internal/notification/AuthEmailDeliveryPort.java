package com.commerceos.identity.internal.notification;

import com.commerceos.shared.security.AuthAudience;
import java.time.Instant;
import java.util.UUID;

/**
 * Internal outbound boundary for verification and password-reset emails. Keeps raw tokens
 * strictly out of logs and sanitized outbox payloads; production fails closed until a real
 * email provider adapter is integrated in Phase 7D.
 */
public interface AuthEmailDeliveryPort {

    enum Template {
        VERIFY_EMAIL,
        RESET_PASSWORD
    }

    record AuthEmailMessage(
            Template template,
            AuthAudience audience,
            UUID tenantId,
            UUID userId,
            String recipientEmail,
            String actionUrl,
            String rawToken,
            Instant expiresAt,
            String correlationId) {
        @Override
        public String toString() {
            return "AuthEmailMessage[template=" + template + ", audience=" + audience + ", userId=" + userId
                    + ", token=[REDACTED], actionUrl=[REDACTED]]";
        }
    }

    /**
     * Verifies upfront that outbound email infrastructure is wired without dispatching any message
     * or leaking account existence. Defaults to ready for controlled in-memory test captors.
     */
    default void assertDeliveryReady() {}

    boolean dispatchAuthEmail(AuthEmailMessage message);
}
