package com.commerceos.platformops.internal.notification;

import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Outbox consumer delegating mapped commerce domain events to {@link NotificationDeliveryService}
 * outside database transactions while leaving unknown/non-commerce events unclaimed.
 */
@Component
public class CommerceNotificationOutboxHandler implements OutboxEventHandler {

    private final NotificationEventMappingPolicy mappingPolicy;
    private final NotificationDeliveryService deliveryService;

    public CommerceNotificationOutboxHandler(
            NotificationEventMappingPolicy mappingPolicy, NotificationDeliveryService deliveryService) {
        this.mappingPolicy = Objects.requireNonNull(mappingPolicy, "mappingPolicy must not be null");
        this.deliveryService = Objects.requireNonNull(deliveryService, "deliveryService must not be null");
    }

    @Override
    public boolean supports(OutboxClaim claim) {
        return claim != null
                && claim.tenantId() != null
                && mappingPolicy.supportsEventType(claim.eventType(), claim.schemaVersion());
    }

    @Override
    public void handle(OutboxClaim claim) {
        deliveryService.processOutboxClaim(claim);
    }

    @Override
    public String consumerGroup() {
        return "NOTIFICATION";
    }
}
