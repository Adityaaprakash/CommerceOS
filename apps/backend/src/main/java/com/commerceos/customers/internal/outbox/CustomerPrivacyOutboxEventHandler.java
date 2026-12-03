package com.commerceos.customers.internal.outbox;

import com.commerceos.customers.domain.CustomerPrivacyPolicy;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Worker outbox acknowledgment handler for {@code customers.privacy.completed.v1} events in
 * Phase 4D prior to Phase 5C..7D notification and analytics subscriber attachment.
 *
 * <p>Prevents indefinite retries into {@code DEAD_LETTER} while explicitly logging that
 * downstream notification/retention consumers remain deferred to later phases.
 */
@Component
public class CustomerPrivacyOutboxEventHandler implements OutboxEventHandler {

    private static final Logger log = LoggerFactory.getLogger(CustomerPrivacyOutboxEventHandler.class);

    private final MeterRegistry meterRegistry;

    public CustomerPrivacyOutboxEventHandler(ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    @Override
    public boolean supports(OutboxClaim claim) {
        return claim != null
                && claim.tenantId() != null
                && CustomerPrivacyPolicy.EVENT_TYPE_PRIVACY_COMPLETED.equals(claim.eventType());
    }

    @Override
    public void handle(OutboxClaim claim) {
        Objects.requireNonNull(claim, "claim must not be null");
        log.info(
                "Privacy completion outbox event acknowledged in Phase 4D (downstreamSubscribers=DEFERRED_TO_PHASE_5_7, emailDelivered=false) tenantId={} eventId={} customerId={}",
                claim.tenantId(),
                claim.eventId(),
                claim.aggregateId());
        if (meterRegistry != null) {
            Counter.builder("commerceos.customers.privacy.outbox_deferred_ack")
                    .register(meterRegistry)
                    .increment();
        }
    }
}
