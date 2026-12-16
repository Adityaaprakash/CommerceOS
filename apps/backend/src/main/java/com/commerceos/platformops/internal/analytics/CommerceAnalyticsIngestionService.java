package com.commerceos.platformops.internal.analytics;

import com.commerceos.orders.application.OrderAnalyticsReadService;
import com.commerceos.orders.application.OrderAnalyticsReadService.CancellationSnapshot;
import com.commerceos.orders.application.OrderAnalyticsReadService.OrderSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService;
import com.commerceos.payments.application.PaymentAnalyticsReadService.CodSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.PaymentTxSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.RefundSnapshot;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Transactional normalization and persistence service ingesting outbox commerce events into
 * deduplicated {@code public.commerce_events} without reintroducing PII or touching financial ledgers.
 */
@Service
public class CommerceAnalyticsIngestionService {

    private static final Logger log = LoggerFactory.getLogger(CommerceAnalyticsIngestionService.class);

    public static final Set<String> SUPPORTED_EVENT_TYPES = Set.of(
            "orders.created.v1",
            "orders.confirmed.v1",
            "payments.captured.v1",
            "payments.cod.collected.v1",
            "payments.cod.reconciled.v1",
            "orders.cancellation_applied.v1",
            "payments.refund_initiated.v1",
            "payments.refund_succeeded.v1",
            "orders.exchange.created.v1",
            "orders.exchange.stock_unavailable_fallback.v1",
            "orders.credit_note_issued.v1",
            "fulfilment.shipment.dispatched.v1",
            "fulfilment.shipment.delivered.v1",
            "RETURN_RESOLVED.v1",
            "RETURN_RESTOCKED.v1",
            "RETURN_QUARANTINED.v1");

    private final CommerceEventJdbcRepository eventRepository;
    private final OrderAnalyticsReadService orderReadService;
    private final PaymentAnalyticsReadService paymentReadService;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CommerceEventNormalizationPolicy normalizationPolicy;
    private final AnalyticsMetrics metrics;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public CommerceAnalyticsIngestionService(
            CommerceEventJdbcRepository eventRepository,
            OrderAnalyticsReadService orderReadService,
            PaymentAnalyticsReadService paymentReadService,
            TenantTransactionExecutor tenantTxExecutor,
            AnalyticsMetrics metrics,
            JsonMapper jsonMapper,
            Clock clock) {
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository must not be null");
        this.orderReadService = Objects.requireNonNull(orderReadService, "orderReadService must not be null");
        this.paymentReadService = Objects.requireNonNull(paymentReadService, "paymentReadService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.normalizationPolicy = new CommerceEventNormalizationPolicy(jsonMapper);
    }

    public boolean supportsEvent(String eventType, int schemaVersion) {
        return eventType != null && schemaVersion == 1 && SUPPORTED_EVENT_TYPES.contains(eventType);
    }

    public int ingestOutboxClaim(OutboxClaim claim) {
        Objects.requireNonNull(claim, "claim must not be null");
        if (claim.tenantId() == null || !supportsEvent(claim.eventType(), claim.schemaVersion())) {
            return 0;
        }
        JsonNode payload = parsePayload(claim.safePayloadJson());
        if (payload != null && payload.has("OUTBOX_UNSUPPORTED_SCHEMA_REDACTED")) {
            return 0;
        }
        UUID tenantId = claim.tenantId();
        Instant ingestedAt = clock.instant();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> ingestClaimInTx(claim, payload, ingestedAt));
    }

    private int ingestClaimInTx(OutboxClaim claim, JsonNode payload, Instant ingestedAt) {
        UUID tenantId = claim.tenantId();
        String eventType = claim.eventType();
        List<CommerceEventRecord> normalized = switch (eventType) {
            case "orders.created.v1", "orders.confirmed.v1" -> normalizeOrderClaim(claim, payload, ingestedAt);
            case "payments.captured.v1" -> normalizePaymentCapturedClaim(claim, payload, ingestedAt);
            case "payments.cod.collected.v1", "payments.cod.reconciled.v1" ->
                normalizeCodClaim(claim, payload, ingestedAt);
            case "orders.cancellation_applied.v1" -> normalizeCancellationClaim(claim, payload, ingestedAt);
            case "payments.refund_initiated.v1", "payments.refund_succeeded.v1" ->
                normalizeRefundClaim(claim, payload, ingestedAt);
            case "orders.exchange.created.v1" -> normalizeExchangeClaim(claim, payload, ingestedAt);
            default -> normalizeLifecycleClaim(claim, payload, ingestedAt);
        };

        int insertedCount = 0;
        for (CommerceEventRecord record : normalized) {
            if (eventRepository.insertIdempotent(record)) {
                metrics.recordEventIngested(record.eventType(), record.eligibleForMetrics());
                insertedCount++;
            }
        }
        return insertedCount;
    }

    private List<CommerceEventRecord> normalizeOrderClaim(OutboxClaim claim, JsonNode payload, Instant ingestedAt) {
        UUID orderId = resolveUuid(payload, "orderId", claim.aggregateId());
        if (orderId == null) {
            return List.of();
        }
        Optional<OrderSnapshot> orderOpt = orderReadService.findOrderSnapshot(claim.tenantId(), orderId);
        if (orderOpt.isEmpty()) {
            log.debug("Skipping analytics ingestion for synthetic missing order {}", orderId);
            return List.of();
        }
        return normalizationPolicy.normalizeOrderLifecycle(
                orderOpt.get(),
                claim.eventId(),
                claim.id(),
                claim.eventType(),
                CommerceEventNormalizationPolicy.SOURCE_OUTBOX,
                ingestedAt);
    }

    private List<CommerceEventRecord> normalizePaymentCapturedClaim(
            OutboxClaim claim, JsonNode payload, Instant ingestedAt) {
        UUID txId = resolveUuid(payload, "paymentTransactionId", claim.aggregateId());
        Optional<PaymentTxSnapshot> txOpt = txId != null
                ? paymentReadService.findPaymentTransactionSnapshot(claim.tenantId(), txId)
                : Optional.empty();
        if (txOpt.isEmpty()) {
            UUID fallbackOrderId = resolveUuid(payload, "orderId", null);
            if (fallbackOrderId == null) {
                return List.of();
            }
            return orderReadService
                    .findOrderSnapshot(claim.tenantId(), fallbackOrderId)
                    .map(order -> normalizationPolicy.normalizeOrderLifecycle(
                            order,
                            claim.eventId(),
                            claim.id(),
                            claim.eventType(),
                            CommerceEventNormalizationPolicy.SOURCE_OUTBOX,
                            ingestedAt))
                    .orElse(List.of());
        }
        PaymentTxSnapshot tx = txOpt.get();
        Optional<OrderSnapshot> orderOpt = orderReadService.findOrderSnapshot(claim.tenantId(), tx.orderId());
        if (orderOpt.isEmpty()) {
            return List.of();
        }
        return normalizationPolicy.normalizePaymentCapture(
                tx,
                orderOpt.get(),
                claim.eventId(),
                claim.id(),
                claim.eventType(),
                CommerceEventNormalizationPolicy.SOURCE_OUTBOX,
                ingestedAt);
    }

    private List<CommerceEventRecord> normalizeCodClaim(OutboxClaim claim, JsonNode payload, Instant ingestedAt) {
        UUID orderId = resolveUuid(payload, "orderId", claim.aggregateId());
        if (orderId == null) {
            return List.of();
        }
        Optional<OrderSnapshot> orderOpt = orderReadService.findOrderSnapshot(claim.tenantId(), orderId);
        Optional<CodSnapshot> codOpt = paymentReadService.findCodCollectionByOrderId(claim.tenantId(), orderId);
        if (orderOpt.isEmpty() || codOpt.isEmpty()) {
            return List.of();
        }
        return normalizationPolicy
                .normalizeCodCollection(
                        codOpt.get(),
                        orderOpt.get(),
                        claim.eventId(),
                        claim.id(),
                        claim.eventType(),
                        CommerceEventNormalizationPolicy.SOURCE_OUTBOX,
                        ingestedAt)
                .map(List::of)
                .orElse(List.of());
    }

    private List<CommerceEventRecord> normalizeCancellationClaim(
            OutboxClaim claim, JsonNode payload, Instant ingestedAt) {
        UUID cancellationId = resolveUuid(payload, "cancellationRequestId", claim.aggregateId());
        if (cancellationId == null) {
            return List.of();
        }
        Optional<CancellationSnapshot> cancelOpt =
                orderReadService.findCancellationSnapshot(claim.tenantId(), cancellationId);
        if (cancelOpt.isEmpty()) {
            return List.of();
        }
        CancellationSnapshot cancel = cancelOpt.get();
        return orderReadService
                .findOrderSnapshot(claim.tenantId(), cancel.orderId())
                .map(order -> normalizationPolicy.normalizeCancellation(
                        cancel,
                        order,
                        claim.eventId(),
                        claim.id(),
                        claim.eventType(),
                        CommerceEventNormalizationPolicy.SOURCE_OUTBOX,
                        ingestedAt))
                .orElse(List.of());
    }

    private List<CommerceEventRecord> normalizeRefundClaim(OutboxClaim claim, JsonNode payload, Instant ingestedAt) {
        UUID refundId = resolveUuid(payload, "refundId", claim.aggregateId());
        if (refundId == null) {
            return List.of();
        }
        Optional<RefundSnapshot> refundOpt = paymentReadService.findRefundSnapshot(claim.tenantId(), refundId);
        if (refundOpt.isEmpty()) {
            return List.of();
        }
        RefundSnapshot refund = refundOpt.get();
        Optional<OrderSnapshot> orderOpt = orderReadService.findOrderSnapshot(claim.tenantId(), refund.orderId());
        if (orderOpt.isEmpty()) {
            return List.of();
        }
        return normalizationPolicy
                .normalizeRefund(
                        refund,
                        orderOpt.get(),
                        claim.eventId(),
                        claim.id(),
                        claim.eventType(),
                        CommerceEventNormalizationPolicy.SOURCE_OUTBOX,
                        ingestedAt)
                .map(List::of)
                .orElse(List.of());
    }

    private List<CommerceEventRecord> normalizeExchangeClaim(OutboxClaim claim, JsonNode payload, Instant ingestedAt) {
        UUID replacementOrderId = resolveUuid(payload, "replacementOrderId", null);
        if (replacementOrderId == null) {
            return List.of();
        }
        return orderReadService
                .findOrderSnapshot(claim.tenantId(), replacementOrderId)
                .map(order -> normalizationPolicy.normalizeOrderLifecycle(
                        order,
                        claim.eventId(),
                        claim.id(),
                        claim.eventType(),
                        CommerceEventNormalizationPolicy.SOURCE_OUTBOX,
                        ingestedAt))
                .orElse(List.of());
    }

    private List<CommerceEventRecord> normalizeLifecycleClaim(OutboxClaim claim, JsonNode payload, Instant ingestedAt) {
        UUID orderId = resolveUuid(payload, "orderId", null);
        if (orderId == null) {
            orderId = resolveUuid(payload, "originalOrderId", null);
        }
        OrderSnapshot optionalOrder = orderId != null
                ? orderReadService.findOrderSnapshot(claim.tenantId(), orderId).orElse(null)
                : null;
        return List.of(normalizationPolicy.normalizeNonFinancialLifecycle(
                claim.tenantId(),
                claim.eventId(),
                claim.id(),
                claim.eventType(),
                claim.aggregateType(),
                claim.aggregateId(),
                optionalOrder,
                ingestedAt,
                ingestedAt));
    }

    private JsonNode parsePayload(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readTree(json);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static UUID resolveUuid(JsonNode payload, String fieldName, String fallbackRaw) {
        if (payload != null && payload.hasNonNull(fieldName)) {
            String text = payload.get(fieldName).asString();
            UUID parsed = tryParseUuid(text);
            if (parsed != null) {
                return parsed;
            }
        }
        return tryParseUuid(fallbackRaw);
    }

    private static UUID tryParseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
