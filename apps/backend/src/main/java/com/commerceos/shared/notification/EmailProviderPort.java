package com.commerceos.shared.notification;

import java.util.Optional;

/**
 * Outbound email provider SPI. Production providers should accept {@link EmailDispatchRequest#idempotencyKey()}
 * when supported and expose safe reconciliation lookup by that key for crash/timeout recovery.
 */
public interface EmailProviderPort {

    EmailDispatchResult send(EmailDispatchRequest request);

    default Optional<EmailDispatchResult> reconcileByIdempotencyKey(String idempotencyKey) {
        return Optional.empty();
    }
}
