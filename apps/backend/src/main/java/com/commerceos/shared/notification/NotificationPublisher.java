package com.commerceos.shared.notification;

import java.util.UUID;

/**
 * Shared notification publication SPI implemented via platformops transactional outbox.
 */
public interface NotificationPublisher {

    UUID publishTenantNotification(NotificationRequest request);

    UUID publishPlatformNotification(NotificationRequest request);
}
