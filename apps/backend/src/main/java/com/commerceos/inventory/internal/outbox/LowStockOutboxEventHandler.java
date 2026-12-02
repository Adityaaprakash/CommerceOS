package com.commerceos.inventory.internal.outbox;

import com.commerceos.inventory.domain.LowStockAlertPolicy;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 4C deferred-notification handler for {@code inventory.low_stock.v1} outbox events.
 *
 * <p>Acknowledges outbox claims cleanly so worker polling marks them {@code PUBLISHED} instead of
 * retrying indefinitely into {@code DEAD_LETTER}, without delivering external emails or recording
 * false delivery status prior to Phase 7D notification pipeline cutover.
 */
@Component
public class LowStockOutboxEventHandler implements OutboxEventHandler {

    private static final Logger log = LoggerFactory.getLogger(LowStockOutboxEventHandler.class);

    private final JsonMapper jsonMapper;
    private final MeterRegistry meterRegistry;

    public LowStockOutboxEventHandler(JsonMapper jsonMapper, ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    @Override
    public boolean supports(OutboxClaim claim) {
        return claim != null
                && claim.tenantId() != null
                && LowStockAlertPolicy.EVENT_TYPE_LOW_STOCK.equals(claim.eventType());
    }

    @Override
    public void handle(OutboxClaim claim) {
        String available = "?";
        String threshold = "?";
        if (claim.safePayloadJson() != null && !claim.safePayloadJson().isBlank()) {
            try {
                JsonNode payload = jsonMapper.readTree(claim.safePayloadJson());
                if (payload.has("available")) {
                    available = payload.path("available").asString();
                }
                if (payload.has("threshold")) {
                    threshold = payload.path("threshold").asString();
                }
            } catch (RuntimeException ex) {
                log.warn(
                        "Failed to parse low-stock outbox summary payload tenantId={} eventId={}",
                        claim.tenantId(),
                        claim.eventId());
            }
        }
        log.info(
                "Low-stock outbox event acknowledged in Phase 4C deferred mode (notificationDelivery=DEFERRED_TO_PHASE_7D, emailDelivered=false) tenantId={} eventId={} inventoryId={} available={} threshold={}",
                claim.tenantId(),
                claim.eventId(),
                claim.aggregateId(),
                available,
                threshold);
        if (meterRegistry != null) {
            Counter.builder("commerceos.inventory.low_stock.outbox_deferred_ack")
                    .register(meterRegistry)
                    .increment();
        }
    }
}
