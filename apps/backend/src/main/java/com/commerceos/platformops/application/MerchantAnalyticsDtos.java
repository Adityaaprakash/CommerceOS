package com.commerceos.platformops.application;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** OpenAPI-typed, PII-free response contracts and query validation types for merchant analytics. */
public final class MerchantAnalyticsDtos {

    private MerchantAnalyticsDtos() {}

    @Schema(description = "Optional KPI focus selector validating requested metric filter cleanly")
    public enum AnalyticsMetricFocus {
        ALL,
        NET_SALES,
        GROSS_SALES,
        GMV,
        ORDERS,
        UNITS,
        REFUNDS,
        COD_COLLECTED,
        CAPTURED_PAYMENT;

        public static AnalyticsMetricFocus fromParam(String raw) {
            if (raw == null || raw.isBlank()) {
                return ALL;
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            for (AnalyticsMetricFocus value : values()) {
                if (value.name().equals(normalized)) {
                    return value;
                }
            }
            throw new IllegalArgumentException("Unsupported analytics metric focus: " + raw);
        }
    }

    @Schema(description = "Materialized rollup freshness metadata for the queried tenant and timezone")
    public record AnalyticsFreshness(
            @Schema(description = "Timestamp of the most recent aggregated bucket watermark in UTC")
            Instant lastAggregatedAt,

            @Schema(description = "Count of dirty date buckets awaiting worker aggregation in the queried timezone")
            int pendingDirtyBuckets,

            @Schema(description = "True when no dirty date buckets remain pending for the queried timezone")
            boolean upToDate) {}

    @Schema(description = "Integer-paise financial and volume KPI summary reconciled identically from daily points")
    public record AnalyticsKpiSummary(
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
            long averageOrderValueGrossPaise,
            long averageOrderValueMerchandisePaise,
            int sourceEventCount) {

        public static AnalyticsKpiSummary empty() {
            return new AnalyticsKpiSummary(
                    0, 0, 0, 0, 0, 0, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0);
        }
    }

    @Schema(description = "Single materialized day rollup row in integer paise without customer PII")
    public record AnalyticsDailyPoint(
            LocalDate metricDay,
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
            int sourceEventCount,
            Instant lastAggregatedAt) {}

    @Schema(description = "Merchant analytics KPI summary and materialized daily trend response")
    public record MerchantAnalyticsResponse(
            UUID tenantId,
            LocalDate startDate,
            LocalDate endDate,
            String timezone,
            int definitionVersion,
            String currency,
            String metricFocus,
            String netSalesFormula,
            AnalyticsFreshness freshness,
            AnalyticsKpiSummary summary,
            List<AnalyticsDailyPoint> dailyTrend) {}
}
