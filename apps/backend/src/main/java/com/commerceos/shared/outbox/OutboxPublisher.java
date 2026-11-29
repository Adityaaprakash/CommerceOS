package com.commerceos.shared.outbox;

import java.util.UUID;

/**
 * Transactional outbox publication boundary implemented by platformops.
 */
public interface OutboxPublisher {

    UUID enqueueTenant(TenantOutboxEvent event);

    UUID enqueuePlatform(PlatformOutboxEvent event);
}
