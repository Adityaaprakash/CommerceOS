package com.commerceos.platformops.internal.notification;

import com.commerceos.shared.outbox.OutboxClaim;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authoritative mapping between CommerceOS outbox events and customer-facing transactional
 * email templates, ensuring redundant technical events do not trigger duplicate emails while
 * unknown/unsupported event types remain unclaimed for standard outbox routing.
 */
@Component
public class NotificationEventMappingPolicy {

    private static final Set<String> SUPPRESSED_INTERNAL_EVENTS = Set.of(
            "orders.created.v1",
            "orders.invoice_issued.v1",
            "orders.completed.v1",
            "fulfilment.shipment.created.v1",
            "fulfilment.shipment.packed.v1",
            "fulfilment.shipment.returned_to_origin.v1",
            "fulfilment.shipment.manual_fallback.v1",
            "RETURN_WITHDRAWN.v1",
            "RETURN_RESTOCKED.v1",
            "RETURN_QUARANTINED.v1",
            "RETURN_RTO_ASSOCIATED.v1",
            "RETURN_RESOLVED.v1",
            "payments.cod.due.v1",
            "payments.cod.collected.v1",
            "payments.cod.reconciled.v1",
            "payments.cod.failed.v1",
            "payments.cod.returned.v1",
            "payments.refund_submitted.v1",
            "payments.refund_external_observed.v1",
            "payments.refund_exception.v1");

    private static final Map<String, StaticMappingSpec> STATIC_MAPPINGS = Map.ofEntries(
            Map.entry(
                    "orders.cancellation_requested.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.CANCELLATION_REQUESTED,
                            "CANCELLATION_REQUEST",
                            "cancellationRequestId",
                            "orderId",
                            false)),
            Map.entry(
                    "orders.cancellation_applied.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.CANCELLATION_CONFIRMED,
                            "CANCELLATION_REQUEST",
                            "cancellationRequestId",
                            "orderId",
                            false)),
            Map.entry(
                    "orders.cancellation_rejected.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.CANCELLATION_REJECTED,
                            "CANCELLATION_REQUEST",
                            "cancellationRequestId",
                            "orderId",
                            false)),
            Map.entry(
                    "fulfilment.shipment.dispatched.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.SHIPMENT_DISPATCHED, "SHIPMENT", "shipmentId", "orderId", false)),
            Map.entry(
                    "fulfilment.shipment.delivered.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.SHIPMENT_DELIVERED, "SHIPMENT", "shipmentId", "orderId", false)),
            Map.entry(
                    "fulfilment.shipment.exception.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.SHIPMENT_DELIVERY_EXCEPTION,
                            "SHIPMENT",
                            "shipmentId",
                            "orderId",
                            true)),
            Map.entry(
                    "fulfilment.shipment.rto.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.SHIPMENT_RTO_INITIATED,
                            "SHIPMENT",
                            "shipmentId",
                            "orderId",
                            false)),
            Map.entry(
                    "RETURN_REQUESTED.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.RETURN_REQUESTED,
                            "RETURN_REQUEST",
                            "returnRequestId",
                            "orderId",
                            false)),
            Map.entry(
                    "RETURN_APPROVED.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.RETURN_APPROVED,
                            "RETURN_REQUEST",
                            "returnRequestId",
                            "orderId",
                            false)),
            Map.entry(
                    "RETURN_REJECTED.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.RETURN_REJECTED,
                            "RETURN_REQUEST",
                            "returnRequestId",
                            "orderId",
                            false)),
            Map.entry(
                    "RETURN_RECEIVED.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.RETURN_RECEIVED,
                            "RETURN_REQUEST",
                            "returnRequestId",
                            "orderId",
                            false)),
            Map.entry(
                    "RETURN_INSPECTED.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.RETURN_INSPECTED,
                            "RETURN_INSPECTION",
                            "returnRequestId",
                            "orderId",
                            true)),
            Map.entry(
                    "orders.exchange.created.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.EXCHANGE_CONFIRMED,
                            "EXCHANGE",
                            "exchangeId",
                            "originalOrderId",
                            false)),
            Map.entry(
                    "orders.exchange.stock_unavailable_fallback.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.EXCHANGE_STOCK_UNAVAILABLE_FALLBACK,
                            "EXCHANGE_FALLBACK",
                            "exchangeId",
                            "originalOrderId",
                            false)),
            Map.entry(
                    "payments.refund_succeeded.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.REFUND_COMPLETED, "REFUND", "refundId", "orderId", false)),
            Map.entry(
                    "payments.refund_failed.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.REFUND_FAILED, "REFUND", "refundId", "orderId", false)),
            Map.entry(
                    "orders.credit_note_issued.v1",
                    new StaticMappingSpec(
                            NotificationTemplateKey.CREDIT_NOTE_ISSUED,
                            "CREDIT_NOTE",
                            "creditNoteId",
                            "orderId",
                            false)));

    private static final Set<String> DYNAMIC_NOTIFICATION_EVENTS = Set.of(
            "orders.confirmed.v1",
            "payments.captured.v1",
            "payments.refund_initiated.v1",
            "payments.refund_required.v1");

    private final JsonMapper jsonMapper;

    public NotificationEventMappingPolicy(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public boolean supportsEventType(String eventType, int schemaVersion) {
        if (eventType == null || schemaVersion != 1) {
            return false;
        }
        return SUPPRESSED_INTERNAL_EVENTS.contains(eventType)
                || STATIC_MAPPINGS.containsKey(eventType)
                || DYNAMIC_NOTIFICATION_EVENTS.contains(eventType);
    }

    public Optional<NotificationMappingDecision> resolve(OutboxClaim claim) {
        if (claim == null || claim.tenantId() == null || !supportsEventType(claim.eventType(), claim.schemaVersion())) {
            return Optional.empty();
        }
        String eventType = claim.eventType();
        if (SUPPRESSED_INTERNAL_EVENTS.contains(eventType)) {
            return Optional.of(NotificationMappingDecision.suppressInternal());
        }

        JsonNode payload = parsePayload(claim.safePayloadJson());
        StaticMappingSpec spec = STATIC_MAPPINGS.get(eventType);
        if (spec != null) {
            String aggType = spec.appendVersion()
                    ? spec.logicalAggregateType() + "_V" + claim.aggregateVersion()
                    : spec.logicalAggregateType();
            return Optional.of(decision(
                    spec.template(),
                    aggType,
                    idOrAggregate(payload, spec.logicalIdField(), claim),
                    payload,
                    spec.orderIdField()));
        }

        if ("orders.confirmed.v1".equals(eventType) || "payments.captured.v1".equals(eventType)) {
            return Optional.of(mapOrderConfirmation(claim, payload));
        }
        return Optional.of(mapRefundInitiation(claim, payload));
    }

    private NotificationMappingDecision mapOrderConfirmation(OutboxClaim claim, JsonNode payload) {
        String exchangeId = textOrNull(payload, "exchangeId");
        if (exchangeId != null && !exchangeId.isBlank()) {
            return NotificationMappingDecision.suppressInternal();
        }
        String orderId = idOrAggregate(payload, "orderId", claim);
        return decision(NotificationTemplateKey.ORDER_CONFIRMED, "ORDER", orderId, payload, "orderId");
    }

    private NotificationMappingDecision mapRefundInitiation(OutboxClaim claim, JsonNode payload) {
        String status = textOrNull(payload, "status");
        String refundId = idOrAggregate(payload, "refundId", claim);
        NotificationTemplateKey key = "SUCCEEDED".equalsIgnoreCase(status)
                ? NotificationTemplateKey.REFUND_COMPLETED
                : NotificationTemplateKey.REFUND_INITIATED;
        return decision(key, "REFUND", refundId, payload, "orderId");
    }

    private static NotificationMappingDecision decision(
            NotificationTemplateKey template,
            String logicalAggregateType,
            String logicalAggregateId,
            JsonNode payload,
            String orderIdField) {
        String resolvedOrderId = textOrNull(payload, orderIdField);
        if (resolvedOrderId == null && "ORDER".equals(logicalAggregateType)) {
            resolvedOrderId = logicalAggregateId;
        }
        return new NotificationMappingDecision(
                Action.SEND_EMAIL,
                template,
                template.currentVersion(),
                logicalAggregateType,
                logicalAggregateId,
                resolvedOrderId,
                payload);
    }

    private JsonNode parsePayload(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return jsonMapper.createObjectNode();
        }
        return jsonMapper.readTree(rawJson);
    }

    private static String idOrAggregate(JsonNode payload, String field, OutboxClaim claim) {
        String fromPayload = textOrNull(payload, field);
        return fromPayload != null ? fromPayload : claim.aggregateId();
    }

    private static String textOrNull(JsonNode payload, String field) {
        if (payload == null || field == null || !payload.hasNonNull(field)) {
            return null;
        }
        String value = payload.get(field).asString();
        return value == null || value.isBlank() ? null : value.trim();
    }

    private record StaticMappingSpec(
            NotificationTemplateKey template,
            String logicalAggregateType,
            String logicalIdField,
            String orderIdField,
            boolean appendVersion) {}

    public enum Action {
        SEND_EMAIL,
        SUPPRESS_INTERNAL
    }

    public record NotificationMappingDecision(
            Action action,
            NotificationTemplateKey templateKey,
            int templateVersion,
            String logicalAggregateType,
            String logicalAggregateId,
            String orderId,
            JsonNode payload) {

        static NotificationMappingDecision suppressInternal() {
            return new NotificationMappingDecision(Action.SUPPRESS_INTERNAL, null, 0, null, null, null, null);
        }
    }
}
