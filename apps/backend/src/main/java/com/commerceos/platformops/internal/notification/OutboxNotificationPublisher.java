package com.commerceos.platformops.internal.notification;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.notification.NotificationPublisher;
import com.commerceos.shared.notification.NotificationRequest;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.PlatformOutboxEvent;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Enqueues transactional notification intents through the durable transactional outbox
 * instead of performing blocking SMTP/provider network calls inside business transactions.
 */
@Service
public class OutboxNotificationPublisher implements NotificationPublisher {

    private static final int NOTIFICATION_SCHEMA_VERSION = 1;

    private final OutboxPublisher outboxPublisher;

    public OutboxNotificationPublisher(OutboxPublisher outboxPublisher) {
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID publishTenantNotification(NotificationRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(request.tenantId(), "tenantId must not be null for tenant notification");

        return outboxPublisher.enqueueTenant(
                new TenantOutboxEvent(
                        request.tenantId(),
                        request.eventId(),
                        request.aggregateType(),
                        request.aggregateId(),
                        0L,
                        eventTypeFor(request.templateKey()),
                        NOTIFICATION_SCHEMA_VERSION,
                        buildSafePayload(request),
                        null,
                        null));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID publishPlatformNotification(NotificationRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        if (request.tenantId() != null) {
            throw new IllegalArgumentException("platform notification must not specify tenantId");
        }

        return outboxPublisher.enqueuePlatform(
                new PlatformOutboxEvent(
                        request.eventId(),
                        request.aggregateType(),
                        request.aggregateId(),
                        0L,
                        eventTypeFor(request.templateKey()),
                        NOTIFICATION_SCHEMA_VERSION,
                        buildSafePayload(request),
                        null,
                        null));
    }

    private static String eventTypeFor(String templateKey) {
        return "notification." + templateKey;
    }

    private static Map<String, Object> buildSafePayload(NotificationRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("templateKey", request.templateKey());
        payload.put("recipientRef", request.recipientRef());
        payload.put("variables", SafeMetadataSanitizer.sanitizeMap(request.safeVariables()));
        return payload;
    }
}
