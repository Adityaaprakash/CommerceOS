package com.commerceos.platformops.internal.analytics;

import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import java.util.Objects;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Outbox consumer normalizing committed commerce domain facts into {@code public.commerce_events}.
 * Ordered ahead of external notification dispatch so internal analytics ingestion completes cleanly
 * without interfering with notification delivery or target-scoped replay.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class CommerceAnalyticsOutboxHandler implements OutboxEventHandler {

    private final CommerceAnalyticsIngestionService ingestionService;

    public CommerceAnalyticsOutboxHandler(CommerceAnalyticsIngestionService ingestionService) {
        this.ingestionService = Objects.requireNonNull(ingestionService, "ingestionService must not be null");
    }

    @Override
    public boolean supports(OutboxClaim claim) {
        return claim != null
                && claim.tenantId() != null
                && ingestionService.supportsEvent(claim.eventType(), claim.schemaVersion());
    }

    @Override
    public void handle(OutboxClaim claim) {
        ingestionService.ingestOutboxClaim(claim);
    }

    @Override
    public String consumerGroup() {
        return "ANALYTICS";
    }
}
