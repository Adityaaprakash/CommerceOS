package com.commerceos.platformops.internal.analytics;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Immutable PII-free normalized commerce event snapshot stored under {@code FORCE RLS}. */
public record CommerceEventRecord(
        UUID id,
        UUID tenantId,
        UUID eventId,
        UUID sourceOutboxId,
        String dedupKey,
        CommerceEventType eventType,
        String sourceEventType,
        int schemaVersion,
        String sourceKind,
        String aggregateType,
        String aggregateId,
        UUID orderId,
        String referenceId,
        String paymentMethod,
        boolean testOrder,
        boolean eligibleForMetrics,
        String exclusionReason,
        String currency,
        long subtotalPaise,
        long discountPaise,
        long shippingPaise,
        long codFeePaise,
        long taxPaise,
        long merchandiseTaxablePaise,
        long grandTotalPaise,
        long capturedAmountPaise,
        long codCollectedPaise,
        long refundAmountPaise,
        long productRefundPaise,
        long cancelledUnrefundedProductPaise,
        int unitsQty,
        boolean fullOrderCancelled,
        Instant occurredAt,
        Instant ingestedAt,
        String factsPayloadJson) {

    public CommerceEventRecord {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(dedupKey, "dedupKey must not be null");
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(sourceEventType, "sourceEventType must not be null");
        Objects.requireNonNull(sourceKind, "sourceKind must not be null");
        Objects.requireNonNull(aggregateType, "aggregateType must not be null");
        Objects.requireNonNull(aggregateId, "aggregateId must not be null");
        Objects.requireNonNull(referenceId, "referenceId must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
        Objects.requireNonNull(ingestedAt, "ingestedAt must not be null");
        if (testOrder && eligibleForMetrics) {
            throw new IllegalArgumentException("Test orders cannot be eligible for production metrics");
        }
    }
}
