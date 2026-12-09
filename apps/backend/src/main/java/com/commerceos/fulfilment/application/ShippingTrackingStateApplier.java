package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.application.ShippingProviderPort.ShippingConnectionContext;
import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShipmentItem;
import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.domain.ShippingConnection;
import com.commerceos.fulfilment.domain.ShippingCredentialsPayload;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.domain.ShippingTrackingEvent;
import com.commerceos.fulfilment.domain.ShippingTrackingEvent.TrackingEventSource;
import com.commerceos.fulfilment.domain.ShiprocketStatusPolicy;
import com.commerceos.fulfilment.internal.persistence.ShipmentJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingTrackingEventJdbcRepository;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService;
import com.commerceos.orders.application.OrderFulfilmentPort;
import com.commerceos.orders.application.OrderFulfilmentPort.OrderFulfilmentContext;
import com.commerceos.orders.application.OrderFulfilmentPort.RecordDeliveryCommand;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Shared in-transaction applier for verified Shiprocket tracking observations (both webhook and
 * polling reconciliation), preserving strict lock hierarchy ({@code orders FOR UPDATE -> shipments
 * FOR UPDATE}), monotonic non-regression, append-only tracking ledger, and delivery settlement.
 */
@Component
class ShippingTrackingStateApplier {

    private static final String EVENT_SHIPMENT_DELIVERED = "fulfilment.shipment.delivered";

    private final ShipmentJdbcRepository shipmentRepository;
    private final ShippingTrackingEventJdbcRepository trackingRepository;
    private final OrderFulfilmentPort orderFulfilmentPort;
    private final ShippingEnvelopeCryptoService cryptoService;
    private final List<ShippingProviderPort> providerPorts;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;

    ShippingTrackingStateApplier(
            ShipmentJdbcRepository shipmentRepository,
            ShippingTrackingEventJdbcRepository trackingRepository,
            OrderFulfilmentPort orderFulfilmentPort,
            ShippingEnvelopeCryptoService cryptoService,
            List<ShippingProviderPort> providerPorts,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher) {
        this.shipmentRepository = Objects.requireNonNull(shipmentRepository);
        this.trackingRepository = Objects.requireNonNull(trackingRepository);
        this.orderFulfilmentPort = Objects.requireNonNull(orderFulfilmentPort);
        this.cryptoService = Objects.requireNonNull(cryptoService);
        this.providerPorts = providerPorts == null ? List.of() : List.copyOf(providerPorts);
        this.auditRecorder = Objects.requireNonNull(auditRecorder);
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher);
    }

    record TrackingObservation(
            TrackingEventSource source,
            Integer statusCode,
            String rawStatus,
            ShipmentState candidateTargetState,
            String activitySummary,
            String trackingUrl,
            Instant deliveredAtHint,
            Instant occurredAt,
            String eventDedupKey,
            String actorId) {}

    ShippingConnectionContext toConnectionContext(ShippingConnection conn) {
        ShippingCredentialsPayload creds = cryptoService.decryptCredentials(
                conn.tenantId(),
                conn.id(),
                conn.credentialVersion(),
                conn.webhookSecretVersion(),
                conn.mode(),
                conn.encryptedCredentials(),
                conn.encryptedWebhookSecret());
        return new ShippingConnectionContext(
                conn.tenantId(),
                conn.id(),
                conn.connectionRef(),
                conn.credentialVersion(),
                conn.mode(),
                conn.pickupLocationName(),
                creds);
    }

    ShippingProviderPort resolveShiprocketPort() {
        return providerPorts.stream()
                .filter(p -> p.provider() == ShippingProvider.SHIPROCKET)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Shiprocket provider adapter unavailable"));
    }

    boolean applyObservationInTx(UUID tenantId, UUID shipmentId, TrackingObservation obs, Instant dbNow) {
        Shipment snapshot = shipmentRepository.findById(tenantId, shipmentId).orElse(null);
        if (snapshot == null) {
            return false;
        }
        OrderFulfilmentContext orderCtx =
                orderFulfilmentPort.lockOrderAndItemsForFulfilment(tenantId, snapshot.orderId());
        List<Shipment> orderShipments = shipmentRepository.lockByOrderIdForUpdate(tenantId, snapshot.orderId());
        Shipment locked = orderShipments.stream()
                .filter(s -> s.id().equals(shipmentId))
                .findFirst()
                .orElse(null);
        if (locked == null || locked.manualFallback()) {
            return false;
        }

        ShipmentState effectiveState = locked.state();
        boolean transitioned = false;
        if (ShiprocketStatusPolicy.shouldApplyTransition(locked.state(), obs.candidateTargetState())) {
            Instant effectiveDeliveredAt = clampDeliveredAt(locked.shippedAt(), obs.deliveredAtHint(), dbNow);
            int updated = shipmentRepository.applyProviderStateTransition(
                    tenantId,
                    locked.id(),
                    locked.state(),
                    locked.version(),
                    obs.candidateTargetState(),
                    obs.statusCode(),
                    SafeMetadataSanitizer.sanitizeSummary(obs.rawStatus(), 120),
                    obs.trackingUrl(),
                    obs.actorId(),
                    effectiveDeliveredAt,
                    dbNow);
            if (updated != 1) {
                throw CommerceOsException.conflict("Concurrent shipment mutation during provider tracking sync.");
            }
            effectiveState = obs.candidateTargetState();
            transitioned = true;

            if (obs.candidateTargetState() == ShipmentState.DELIVERED) {
                completeOrderDelivery(tenantId, locked, orderShipments, orderCtx.dbNow(), obs.actorId());
            }
            recordTransitionAudit(tenantId, locked, effectiveState, obs, dbNow);
        } else {
            shipmentRepository.updateProviderTrackingMetadata(
                    tenantId,
                    locked.id(),
                    locked.version(),
                    obs.statusCode(),
                    SafeMetadataSanitizer.sanitizeSummary(obs.rawStatus(), 120),
                    dbNow);
        }

        trackingRepository.insertIfAbsent(new ShippingTrackingEvent(
                UUID.randomUUID(),
                tenantId,
                locked.id(),
                obs.source(),
                obs.statusCode(),
                SafeMetadataSanitizer.sanitizeSummary(obs.rawStatus(), 120),
                effectiveState,
                SafeMetadataSanitizer.sanitizeSummary(obs.activitySummary(), 240),
                obs.eventDedupKey(),
                obs.occurredAt() != null ? obs.occurredAt() : dbNow,
                dbNow));
        return transitioned;
    }

    private void completeOrderDelivery(
            UUID tenantId, Shipment locked, List<Shipment> orderShipments, Instant now, String actorId) {
        List<ShipmentItem> shipmentItems = shipmentRepository.findItemsByShipmentId(tenantId, locked.id());
        Map<UUID, Integer> deliveredQtyByOrderItemId = new LinkedHashMap<>();
        for (ShipmentItem si : shipmentItems) {
            deliveredQtyByOrderItemId.merge(si.orderItemId(), si.quantity(), Math::addExact);
        }
        boolean allShipmentsDelivered = orderShipments.stream()
                .filter(s -> s.state().consumesOrderAllowance())
                .allMatch(s -> s.id().equals(locked.id()) || s.state() == ShipmentState.DELIVERED);
        orderFulfilmentPort.recordDeliveryOnOrder(new RecordDeliveryCommand(
                tenantId,
                locked.orderId(),
                locked.id(),
                deliveredQtyByOrderItemId,
                allShipmentsDelivered,
                ActorType.SYSTEM,
                actorId,
                null));
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "SHIPMENT",
                locked.id().toString(),
                locked.version() + 1L,
                EVENT_SHIPMENT_DELIVERED,
                1,
                Map.of(
                        "shipmentId", locked.id().toString(),
                        "orderId", locked.orderId().toString(),
                        "state", ShipmentState.DELIVERED.name()),
                now,
                null));
    }

    private void recordTransitionAudit(
            UUID tenantId, Shipment locked, ShipmentState newState, TrackingObservation obs, Instant now) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("orderId", locked.orderId().toString());
        meta.put("priorState", locked.state().name());
        meta.put("newState", newState.name());
        meta.put("source", obs.source().name());
        if (obs.statusCode() != null) {
            meta.put("providerStatusCode", obs.statusCode());
        }
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                obs.actorId(),
                ActorType.SYSTEM,
                null,
                "fulfilment.shipment_tracking_" + newState.name().toLowerCase(),
                "shipment:" + locked.id(),
                AuditResult.SUCCESS,
                SafeMetadataSanitizer.sanitizeMap(meta),
                now,
                null));
    }

    private static Instant clampDeliveredAt(Instant shippedAt, Instant deliveredHint, Instant dbNow) {
        Instant candidate = deliveredHint != null ? deliveredHint : dbNow;
        if (shippedAt != null && candidate.isBefore(shippedAt)) {
            return dbNow.isBefore(shippedAt) ? shippedAt : dbNow;
        }
        return candidate;
    }
}
