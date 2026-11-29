package com.commerceos.shared.notification;

/**
 * Outbound email provider SPI. Only the non-production logging adapter exists in Phase 1C;
 * production email provider integration belongs to Phases 2A/7D.
 */
public interface EmailProviderPort {

    EmailDispatchResult send(EmailDispatchRequest request);
}
