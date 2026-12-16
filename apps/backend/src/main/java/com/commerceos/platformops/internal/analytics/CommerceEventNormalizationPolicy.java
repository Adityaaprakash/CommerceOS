package com.commerceos.platformops.internal.analytics;

import com.commerceos.orders.application.OrderAnalyticsReadService.CancellationSnapshot;
import com.commerceos.orders.application.OrderAnalyticsReadService.CancelledLineSnapshot;
import com.commerceos.orders.application.OrderAnalyticsReadService.OrderItemSnapshot;
import com.commerceos.orders.application.OrderAnalyticsReadService.OrderSnapshot;
import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.PaymentAnalyticsReadService.CodSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.PaymentTxSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.RefundItemSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.RefundSnapshot;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.payments.domain.RefundStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure normalization policy translating authoritative order, payment, COD, cancellation,
 * replacement, and refund snapshots into deduplicated PII-free {@link CommerceEventRecord} facts.
 */
public final class CommerceEventNormalizationPolicy {

    public static final String SOURCE_OUTBOX = "OUTBOX";
    public static final String SOURCE_BACKFILL = "BACKFILL";

    private static final long MAX_SAFE_PAISE = 9_007_199_254_740_991L;

    private final JsonMapper jsonMapper;

    public CommerceEventNormalizationPolicy(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public static UUID deterministicEventId(UUID tenantId, String dedupKey) {
        String key = "commerceos-analytics:" + tenantId + ":" + dedupKey;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    public List<CommerceEventRecord> normalizeOrderLifecycle(
            OrderSnapshot order,
            UUID sourceEventId,
            UUID sourceOutboxId,
            String sourceEventType,
            String sourceKind,
            Instant ingestedAt) {
        Objects.requireNonNull(order, "order must not be null");
        if (order.status() == OrderStatus.PENDING_PAYMENT || order.status() == OrderStatus.EXPIRED) {
            return List.of();
        }
        List<CommerceEventRecord> out = new ArrayList<>(2);
        normalizePrimaryOrReplacementOrder(
                        order, sourceEventId, sourceOutboxId, sourceEventType, sourceKind, ingestedAt)
                .ifPresent(out::add);
        if (order.status() == OrderStatus.CANCELLED && order.exchangeId() == null) {
            out.add(buildFullOrderCancelledStateRecord(order, sourceOutboxId, sourceEventType, sourceKind, ingestedAt));
        }
        return List.copyOf(out);
    }

    public Optional<CommerceEventRecord> normalizePrimaryOrReplacementOrder(
            OrderSnapshot order,
            UUID sourceEventId,
            UUID sourceOutboxId,
            String sourceEventType,
            String sourceKind,
            Instant ingestedAt) {
        Objects.requireNonNull(order, "order must not be null");
        if (order.status() == OrderStatus.PENDING_PAYMENT || order.status() == OrderStatus.EXPIRED) {
            return Optional.empty();
        }
        boolean replacement = order.exchangeId() != null || order.parentOrderId() != null;
        if (replacement) {
            return Optional.of(buildReplacementOrderRecord(
                    order, sourceEventId, sourceOutboxId, sourceEventType, sourceKind, ingestedAt));
        }
        return Optional.of(buildConfirmedPrimaryOrderRecord(
                order, sourceEventId, sourceOutboxId, sourceEventType, sourceKind, ingestedAt));
    }

    private CommerceEventRecord buildReplacementOrderRecord(
            OrderSnapshot order,
            UUID sourceEventId,
            UUID sourceOutboxId,
            String sourceEventType,
            String sourceKind,
            Instant ingestedAt) {
        boolean test = order.testOrder();
        String dedupKey = "REPLACEMENT_CONFIRMED:" + order.id();
        UUID eventId = resolveEventId(sourceEventId, order.tenantId(), dedupKey);
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("exchangeId", String.valueOf(order.exchangeId()));
        facts.put("parentOrderId", String.valueOf(order.parentOrderId()));
        facts.put("replacementNoRevenue", true);
        return new CommerceEventRecord(
                UUID.randomUUID(),
                order.tenantId(),
                eventId,
                sourceOutboxId,
                dedupKey,
                CommerceEventType.REPLACEMENT_ORDER_CONFIRMED,
                sourceEventType,
                1,
                sourceKind,
                "Order",
                order.id().toString(),
                order.id(),
                order.id().toString(),
                order.paymentMethod().name(),
                test,
                !test,
                test ? "TEST_ORDER" : "REPLACEMENT_NO_REVENUE",
                order.currency(),
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0,
                false,
                order.authoritativeConfirmedAt(),
                ingestedAt,
                writeJson(facts));
    }

    private CommerceEventRecord buildConfirmedPrimaryOrderRecord(
            OrderSnapshot order,
            UUID sourceEventId,
            UUID sourceOutboxId,
            String sourceEventType,
            String sourceKind,
            Instant ingestedAt) {
        boolean test = order.testOrder();
        String dedupKey = "ORDER_CONFIRMED:" + order.id();
        UUID eventId = resolveEventId(sourceEventId, order.tenantId(), dedupKey);

        long merchandiseTaxable = 0L;
        int unitsSold = 0;
        if (!test) {
            for (OrderItemSnapshot item : order.items()) {
                merchandiseTaxable = checkedAdd(merchandiseTaxable, item.taxablePaise(), "merchandiseTaxablePaise");
                unitsSold = Math.addExact(unitsSold, item.orderedQty());
            }
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("status", order.status().name());
        facts.put("paymentMethod", order.paymentMethod().name());
        facts.put("isTest", test);

        return new CommerceEventRecord(
                UUID.randomUUID(),
                order.tenantId(),
                eventId,
                sourceOutboxId,
                dedupKey,
                CommerceEventType.ORDER_CONFIRMED,
                sourceEventType,
                1,
                sourceKind,
                "Order",
                order.id().toString(),
                order.id(),
                order.id().toString(),
                order.paymentMethod().name(),
                test,
                !test,
                test ? "TEST_ORDER" : null,
                order.currency(),
                test ? 0L : order.subtotalPaise(),
                test ? 0L : order.discountPaise(),
                test ? 0L : order.netShippingPaise(),
                test ? 0L : order.codFeePaise(),
                test ? 0L : order.taxPaise(),
                merchandiseTaxable,
                test ? 0L : order.grandTotalPaise(),
                0L,
                0L,
                0L,
                0L,
                0L,
                unitsSold,
                false,
                order.authoritativeConfirmedAt(),
                ingestedAt,
                writeJson(facts));
    }

    public List<CommerceEventRecord> normalizePaymentCapture(
            PaymentTxSnapshot tx,
            OrderSnapshot order,
            UUID sourceEventId,
            UUID sourceOutboxId,
            String sourceEventType,
            String sourceKind,
            Instant ingestedAt) {
        Objects.requireNonNull(tx, "tx must not be null");
        Objects.requireNonNull(order, "order must not be null");

        List<CommerceEventRecord> records = new ArrayList<>(2);
        boolean recognizedOrderCapture = tx.commercialStatus() == CommercialProcessingStatus.CONFIRMED_ORDER
                || tx.commercialStatus() == CommercialProcessingStatus.LATE_CAPTURE_RECOVERED;

        if (recognizedOrderCapture
                && order.status() != OrderStatus.PENDING_PAYMENT
                && order.status() != OrderStatus.EXPIRED) {
            normalizeOrderLifecycle(order, sourceEventId, sourceOutboxId, sourceEventType, sourceKind, ingestedAt)
                    .forEach(records::add);
        }

        boolean test = order.testOrder();
        boolean eligible = !test && recognizedOrderCapture;
        String exclusion = test
                ? "TEST_ORDER"
                : (recognizedOrderCapture ? null : tx.commercialStatus().name());
        String dedupKey = "PAYMENT_CAPTURED:" + tx.id();
        UUID eventId = sourceEventId != null
                ? deterministicSubEventId(sourceEventId, dedupKey)
                : deterministicEventId(tx.tenantId(), dedupKey);

        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("commercialStatus", tx.commercialStatus().name());
        facts.put("isTest", test);

        records.add(new CommerceEventRecord(
                UUID.randomUUID(),
                tx.tenantId(),
                eventId,
                sourceOutboxId,
                dedupKey,
                CommerceEventType.PAYMENT_CAPTURED,
                sourceEventType,
                1,
                sourceKind,
                "PaymentTransaction",
                tx.id().toString(),
                order.id(),
                tx.id().toString(),
                order.paymentMethod().name(),
                test,
                eligible,
                exclusion,
                tx.currency(),
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                eligible ? tx.amountPaise() : 0L,
                0L,
                0L,
                0L,
                0L,
                0,
                false,
                tx.occurredAt(),
                ingestedAt,
                writeJson(facts)));
        return List.copyOf(records);
    }

    public Optional<CommerceEventRecord> normalizeCodCollection(
            CodSnapshot cod,
            OrderSnapshot order,
            UUID sourceEventId,
            UUID sourceOutboxId,
            String sourceEventType,
            String sourceKind,
            Instant ingestedAt) {
        Objects.requireNonNull(cod, "cod must not be null");
        Objects.requireNonNull(order, "order must not be null");
        if (cod.status() != CodCollectionStatus.COLLECTED && cod.status() != CodCollectionStatus.RECONCILED) {
            return Optional.empty();
        }
        if (order.status() == OrderStatus.PENDING_PAYMENT || order.status() == OrderStatus.EXPIRED) {
            return Optional.empty();
        }
        boolean test = order.testOrder();
        String dedupKey = "COD_COLLECTED:" + order.id();
        UUID eventId = sourceEventId != null
                ? deterministicSubEventId(sourceEventId, dedupKey)
                : deterministicEventId(order.tenantId(), dedupKey);
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("codStatus", cod.status().name());
        facts.put("isTest", test);
        return Optional.of(new CommerceEventRecord(
                UUID.randomUUID(),
                order.tenantId(),
                eventId,
                sourceOutboxId,
                dedupKey,
                CommerceEventType.COD_COLLECTED,
                sourceEventType,
                1,
                sourceKind,
                "CodCollection",
                cod.id().toString(),
                order.id(),
                cod.id().toString(),
                order.paymentMethod().name(),
                test,
                !test,
                test ? "TEST_ORDER" : null,
                cod.currency(),
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                test ? 0L : cod.collectedAmountPaise(),
                0L,
                0L,
                0L,
                0,
                false,
                cod.authoritativeOccurredAt(),
                ingestedAt,
                writeJson(facts)));
    }

    public List<CommerceEventRecord> normalizeCancellation(
            CancellationSnapshot cancellation,
            OrderSnapshot order,
            UUID sourceEventId,
            UUID sourceOutboxId,
            String sourceEventType,
            String sourceKind,
            Instant ingestedAt) {
        Objects.requireNonNull(cancellation, "cancellation must not be null");
        Objects.requireNonNull(order, "order must not be null");
        if (!isApplicableCancellation(cancellation, order)) {
            return List.of();
        }
        List<CommerceEventRecord> records = new ArrayList<>(2);
        boolean test = order.testOrder();
        boolean replacement = order.exchangeId() != null || order.parentOrderId() != null;
        boolean hasRefundRecovery = cancellation.financialRecoveryReference() != null;
        long unrefundedProductPaise = (!test && !replacement && !hasRefundRecovery)
                ? computeUnrefundedCancelledProductPaise(cancellation, order)
                : 0L;

        String dedupKey = "CANCELLATION:" + cancellation.id();
        UUID eventId = resolveEventId(sourceEventId, order.tenantId(), dedupKey);
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("cancellationStatus", cancellation.status().name());
        facts.put("hasRefundRecovery", hasRefundRecovery);
        facts.put("isTest", test);

        records.add(new CommerceEventRecord(
                UUID.randomUUID(),
                order.tenantId(),
                eventId,
                sourceOutboxId,
                dedupKey,
                CommerceEventType.ORDER_CANCELLED,
                sourceEventType,
                1,
                sourceKind,
                "CANCELLATION_REQUEST",
                cancellation.id().toString(),
                order.id(),
                cancellation.id().toString(),
                order.paymentMethod().name(),
                test,
                !test && !replacement,
                test ? "TEST_ORDER" : (replacement ? "REPLACEMENT_NO_REVENUE" : null),
                order.currency(),
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                unrefundedProductPaise,
                0,
                false,
                cancellation.authoritativeOccurredAt(),
                ingestedAt,
                writeJson(facts)));

        if (order.status() == OrderStatus.CANCELLED && !replacement) {
            records.add(
                    buildFullOrderCancelledStateRecord(order, sourceOutboxId, sourceEventType, sourceKind, ingestedAt));
        }
        return List.copyOf(records);
    }

    public Optional<CommerceEventRecord> normalizeRefund(
            RefundSnapshot refund,
            OrderSnapshot order,
            UUID sourceEventId,
            UUID sourceOutboxId,
            String sourceEventType,
            String sourceKind,
            Instant ingestedAt) {
        Objects.requireNonNull(refund, "refund must not be null");
        Objects.requireNonNull(order, "order must not be null");
        if (refund.status() != RefundStatus.SUCCEEDED) {
            return Optional.empty();
        }
        boolean test = order.testOrder();
        String dedupKey = "REFUND_SUCCEEDED:" + refund.id();
        UUID eventId = resolveEventId(sourceEventId, refund.tenantId(), dedupKey);
        RefundBreakdown breakdown = test ? new RefundBreakdown(0L, 0) : computeProductRefundBreakdown(refund, order);

        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("refundChannel", refund.refundChannel().name());
        facts.put("refundSourceType", refund.refundSourceType().name());
        facts.put("isTest", test);

        return Optional.of(new CommerceEventRecord(
                UUID.randomUUID(),
                refund.tenantId(),
                eventId,
                sourceOutboxId,
                dedupKey,
                CommerceEventType.REFUND_SUCCEEDED,
                sourceEventType,
                1,
                sourceKind,
                "Refund",
                refund.id().toString(),
                order.id(),
                refund.id().toString(),
                order.paymentMethod().name(),
                test,
                !test,
                test ? "TEST_ORDER" : null,
                refund.currency(),
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                test ? 0L : refund.amountPaise(),
                breakdown.productRefundPaise(),
                0L,
                breakdown.refundedUnits(),
                false,
                refund.authoritativeOccurredAt(),
                ingestedAt,
                writeJson(facts)));
    }

    private static boolean isApplicableCancellation(CancellationSnapshot cancellation, OrderSnapshot order) {
        boolean applied = cancellation.status() == CancellationRequestStatus.APPLIED
                || cancellation.status() == CancellationRequestStatus.RECOVERY_REQUIRED;
        boolean orderEligible = order.status() != OrderStatus.PENDING_PAYMENT && order.status() != OrderStatus.EXPIRED;
        return applied && orderEligible;
    }

    private static long computeUnrefundedCancelledProductPaise(CancellationSnapshot cancellation, OrderSnapshot order) {
        long unrefundedProductPaise = 0L;
        for (CancelledLineSnapshot line : cancellation.lines()) {
            OrderItemSnapshot oi = findOrderItem(order, line.orderItemId());
            if (oi == null || oi.orderedQty() <= 0 || line.quantity() <= 0) {
                continue;
            }
            long lineProduct = line.quantity() >= oi.orderedQty()
                    ? oi.taxablePaise()
                    : BigDecimal.valueOf(oi.taxablePaise())
                            .multiply(BigDecimal.valueOf(line.quantity()))
                            .divide(BigDecimal.valueOf(oi.orderedQty()), 0, RoundingMode.HALF_UP)
                            .longValueExact();
            unrefundedProductPaise = checkedAdd(unrefundedProductPaise, lineProduct, "cancelledUnrefundedProductPaise");
        }
        return unrefundedProductPaise;
    }

    private static RefundBreakdown computeProductRefundBreakdown(RefundSnapshot refund, OrderSnapshot order) {
        long productRefundPaise = 0L;
        int refundedUnits = 0;
        long orderMerchandiseTaxable = order.items().stream()
                .mapToLong(OrderItemSnapshot::taxablePaise)
                .reduce(0L, (a, b) -> checkedAdd(a, b, "orderMerchandiseTaxable"));
        for (RefundItemSnapshot ri : refund.items()) {
            if (ri.componentType() == RefundItemComponentType.ITEM) {
                refundedUnits = Math.addExact(refundedUnits, ri.quantity());
                long part = computeExTaxItemRefundPaise(findOrderItem(order, ri.orderItemId()), ri);
                productRefundPaise = checkedAdd(productRefundPaise, part, "productRefundPaise");
            } else if (ri.componentType() == RefundItemComponentType.ORDER_ADJUSTMENT) {
                long adjPart =
                        prorateOrderAdjustment(ri.amountPaise(), orderMerchandiseTaxable, order.grandTotalPaise());
                productRefundPaise = checkedAdd(productRefundPaise, adjPart, "productRefundPaise");
            }
        }
        return new RefundBreakdown(Math.min(refund.amountPaise(), productRefundPaise), refundedUnits);
    }

    private static long prorateOrderAdjustment(
            long adjustmentPaise, long orderMerchandiseTaxable, long grandTotalPaise) {
        if (grandTotalPaise <= 0L || orderMerchandiseTaxable <= 0L || adjustmentPaise <= 0L) {
            return 0L;
        }
        long prorated = BigDecimal.valueOf(adjustmentPaise)
                .multiply(BigDecimal.valueOf(orderMerchandiseTaxable))
                .divide(BigDecimal.valueOf(grandTotalPaise), 0, RoundingMode.HALF_UP)
                .longValueExact();
        return Math.min(adjustmentPaise, prorated);
    }

    private static UUID resolveEventId(UUID sourceEventId, UUID tenantId, String dedupKey) {
        return sourceEventId != null
                ? deterministicSubEventId(sourceEventId, dedupKey)
                : deterministicEventId(tenantId, dedupKey);
    }

    private record RefundBreakdown(long productRefundPaise, int refundedUnits) {}

    public CommerceEventRecord normalizeNonFinancialLifecycle(
            UUID tenantId,
            UUID sourceEventId,
            UUID sourceOutboxId,
            String sourceEventType,
            String aggregateType,
            String aggregateId,
            OrderSnapshot optionalOrder,
            Instant occurredAt,
            Instant ingestedAt) {
        boolean test = optionalOrder != null && optionalOrder.testOrder();
        String dedupKey = "LIFECYCLE:" + sourceEventType + ":" + aggregateId;
        UUID eventId = sourceEventId != null
                ? deterministicSubEventId(sourceEventId, dedupKey)
                : deterministicEventId(tenantId, dedupKey);
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("nonFinancial", true);
        facts.put("sourceEventType", sourceEventType);
        facts.put("isTest", test);
        return new CommerceEventRecord(
                UUID.randomUUID(),
                tenantId,
                eventId,
                sourceOutboxId,
                dedupKey,
                CommerceEventType.NON_FINANCIAL_LIFECYCLE,
                sourceEventType,
                1,
                SOURCE_OUTBOX,
                aggregateType,
                aggregateId,
                optionalOrder != null ? optionalOrder.id() : null,
                aggregateId,
                optionalOrder != null ? optionalOrder.paymentMethod().name() : null,
                test,
                false,
                test ? "TEST_ORDER" : "NON_FINANCIAL_LIFECYCLE",
                "INR",
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0,
                false,
                occurredAt,
                ingestedAt,
                writeJson(facts));
    }

    private CommerceEventRecord buildFullOrderCancelledStateRecord(
            OrderSnapshot order, UUID sourceOutboxId, String sourceEventType, String sourceKind, Instant ingestedAt) {
        boolean test = order.testOrder();
        String dedupKey = "ORDER_CANCELLED_STATE:" + order.id();
        UUID eventId = deterministicEventId(order.tenantId(), dedupKey);
        Instant occurred = order.cancelledAt() != null ? order.cancelledAt() : order.authoritativeConfirmedAt();
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("fullOrderCancelled", true);
        facts.put("isTest", test);
        return new CommerceEventRecord(
                UUID.randomUUID(),
                order.tenantId(),
                eventId,
                sourceOutboxId,
                dedupKey,
                CommerceEventType.ORDER_CANCELLED,
                sourceEventType,
                1,
                sourceKind,
                "Order",
                order.id().toString(),
                order.id(),
                order.id().toString(),
                order.paymentMethod().name(),
                test,
                !test,
                test ? "TEST_ORDER" : null,
                order.currency(),
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0,
                !test,
                occurred,
                ingestedAt,
                writeJson(facts));
    }

    private static long computeExTaxItemRefundPaise(OrderItemSnapshot oi, RefundItemSnapshot ri) {
        if (oi == null || oi.lineTotalPaise() <= 0L || ri.amountPaise() <= 0L) {
            return 0L;
        }
        if (oi.taxTotalPaise() == 0L) {
            return Math.min(ri.amountPaise(), oi.taxablePaise());
        }
        if (ri.quantity() == oi.orderedQty() && ri.amountPaise() == oi.lineTotalPaise()) {
            return oi.taxablePaise();
        }
        long prorated = BigDecimal.valueOf(ri.amountPaise())
                .multiply(BigDecimal.valueOf(oi.taxablePaise()))
                .divide(BigDecimal.valueOf(oi.lineTotalPaise()), 0, RoundingMode.HALF_UP)
                .longValueExact();
        return Math.min(oi.taxablePaise(), Math.min(ri.amountPaise(), prorated));
    }

    private static OrderItemSnapshot findOrderItem(OrderSnapshot order, UUID orderItemId) {
        if (orderItemId == null) {
            return null;
        }
        for (OrderItemSnapshot item : order.items()) {
            if (item.id().equals(orderItemId)) {
                return item;
            }
        }
        return null;
    }

    private static UUID deterministicSubEventId(UUID sourceEventId, String dedupKey) {
        String key = sourceEventId + ":" + dedupKey;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    private static long checkedAdd(long a, long b, String field) {
        long sum = Math.addExact(a, b);
        if (sum > MAX_SAFE_PAISE) {
            throw new IllegalArgumentException(field + " exceeds MAX_SAFE_PAISE");
        }
        return sum;
    }

    private String writeJson(Map<String, Object> facts) {
        return jsonMapper.writeValueAsString(facts);
    }
}
