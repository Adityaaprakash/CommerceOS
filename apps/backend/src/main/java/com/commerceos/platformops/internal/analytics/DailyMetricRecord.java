package com.commerceos.platformops.internal.analytics;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable persisted rollup row stored in {@code public.daily_metrics} for a specific tenant,
 * calendar day, supported timezone ({@code UTC} or {@code Asia/Kolkata}), definition version, and currency.
 */
public record DailyMetricRecord(
        UUID id,
        UUID tenantId,
        LocalDate metricDay,
        AnalyticsTimezone timezone,
        int definitionVersion,
        String currency,
        int eligibleOrderCount,
        int prepaidOrderCount,
        int codOrderCount,
        int replacementOrderCount,
        int cancelledOrderCount,
        int refundCount,
        int unitsSold,
        long grossMerchandiseValuePaise,
        long grossSalesPaise,
        long discountsPaise,
        long merchandiseTaxablePaise,
        long shippingPaise,
        long codFeePaise,
        long taxPaise,
        long capturedPaymentPaise,
        long codCollectedPaise,
        long successfulRefundPaise,
        long recognizedProductRefundPaise,
        long cancelledUnrefundedProductPaise,
        long netSalesPaise,
        String metricsJson,
        int sourceEventCount,
        Instant lastAggregatedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public DailyMetricRecord {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(metricDay, "metricDay must not be null");
        Objects.requireNonNull(timezone, "timezone must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(metricsJson, "metricsJson must not be null");
        Objects.requireNonNull(lastAggregatedAt, "lastAggregatedAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (prepaidOrderCount + codOrderCount != eligibleOrderCount) {
            throw new IllegalArgumentException("prepaidOrderCount + codOrderCount must equal eligibleOrderCount");
        }
        long expectedNetSales = Math.subtractExact(
                Math.subtractExact(merchandiseTaxablePaise, recognizedProductRefundPaise),
                cancelledUnrefundedProductPaise);
        if (netSalesPaise != expectedNetSales) {
            throw new IllegalArgumentException("netSalesPaise must equal net formula output");
        }
    }
}
