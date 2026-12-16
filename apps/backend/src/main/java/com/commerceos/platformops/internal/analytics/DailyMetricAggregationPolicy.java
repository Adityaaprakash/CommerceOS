package com.commerceos.platformops.internal.analytics;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure deterministic rollup rules and {@code metrics} JSONB serializer shared across live SQL
 * aggregation and domain verification tests ({@code BR-DATA-03}).
 */
public final class DailyMetricAggregationPolicy {

    public static final String DEFAULT_CURRENCY = "INR";
    public static final String NET_SALES_FORMULA =
            "merchandise_taxable_paise - recognized_product_refund_paise - cancelled_unrefunded_product_paise";

    private DailyMetricAggregationPolicy() {}

    public record BucketSummary(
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
            long refundedUnitsQty,
            int sourceEventCount) {}

    public static BucketSummary aggregateInMemory(
            List<CommerceEventRecord> events, LocalDate metricDay, AnalyticsTimezone timezone, String currency) {
        Objects.requireNonNull(events, "events must not be null");
        Objects.requireNonNull(metricDay, "metricDay must not be null");
        Objects.requireNonNull(timezone, "timezone must not be null");
        String targetCurrency = currency == null || currency.isBlank() ? DEFAULT_CURRENCY : currency.trim();
        Instant startUtc = timezone.dayStartUtc(metricDay);
        Instant endUtc = timezone.nextDayStartUtc(metricDay);

        Accumulator acc = new Accumulator();
        for (CommerceEventRecord event : events) {
            if (isEligibleInWindow(event, startUtc, endUtc, targetCurrency)) {
                acc.accept(event);
            }
        }
        return acc.toSummary();
    }

    public static boolean isEligibleInWindow(
            CommerceEventRecord event, Instant startUtc, Instant endUtc, String currency) {
        if (event == null || event.testOrder() || !event.eligibleForMetrics()) {
            return false;
        }
        if (!currency.equals(event.currency())) {
            return false;
        }
        Instant occurred = event.occurredAt();
        return !occurred.isBefore(startUtc) && occurred.isBefore(endUtc);
    }

    public static DailyMetricRecord buildRecord(
            UUID tenantId,
            LocalDate metricDay,
            AnalyticsTimezone timezone,
            int definitionVersion,
            String currency,
            BucketSummary summary,
            Instant now,
            JsonMapper jsonMapper) {
        String metricsJson = buildMetricsJson(metricDay, timezone, definitionVersion, currency, summary, jsonMapper);
        return new DailyMetricRecord(
                UUID.randomUUID(),
                tenantId,
                metricDay,
                timezone,
                definitionVersion,
                currency,
                summary.eligibleOrderCount(),
                summary.prepaidOrderCount(),
                summary.codOrderCount(),
                summary.replacementOrderCount(),
                summary.cancelledOrderCount(),
                summary.refundCount(),
                summary.unitsSold(),
                summary.grossMerchandiseValuePaise(),
                summary.grossSalesPaise(),
                summary.discountsPaise(),
                summary.merchandiseTaxablePaise(),
                summary.shippingPaise(),
                summary.codFeePaise(),
                summary.taxPaise(),
                summary.capturedPaymentPaise(),
                summary.codCollectedPaise(),
                summary.successfulRefundPaise(),
                summary.recognizedProductRefundPaise(),
                summary.cancelledUnrefundedProductPaise(),
                summary.netSalesPaise(),
                metricsJson,
                summary.sourceEventCount(),
                now,
                1L,
                now,
                now);
    }

    public static String buildMetricsJson(
            LocalDate metricDay,
            AnalyticsTimezone timezone,
            int definitionVersion,
            String currency,
            BucketSummary summary,
            JsonMapper jsonMapper) {
        Instant windowStart = timezone.dayStartUtc(metricDay);
        Instant windowEnd = timezone.nextDayStartUtc(metricDay);
        long avgGrossPaise =
                summary.eligibleOrderCount() > 0 ? summary.grossSalesPaise() / summary.eligibleOrderCount() : 0L;
        long avgMerchandisePaise = summary.eligibleOrderCount() > 0
                ? summary.merchandiseTaxablePaise() / summary.eligibleOrderCount()
                : 0L;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("definitionVersion", definitionVersion);
        payload.put("timezone", timezone.zoneName());
        payload.put("currency", currency);
        payload.put("windowStartUtc", windowStart.toString());
        payload.put("windowEndUtc", windowEnd.toString());
        payload.put("netSalesFormula", NET_SALES_FORMULA);
        payload.put("averageOrderValueGrossPaise", avgGrossPaise);
        payload.put("averageOrderValueMerchandisePaise", avgMerchandisePaise);
        payload.put("refundedUnitsQty", summary.refundedUnitsQty());
        try {
            return jsonMapper.writeValueAsString(payload);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to serialize daily metrics payload", ex);
        }
    }

    private static final class Accumulator {
        private int eligibleOrders;
        private int prepaidOrders;
        private int codOrders;
        private int replacements;
        private int cancelledOrders;
        private int refunds;
        private int unitsSold;
        private long gmv;
        private long grossSales;
        private long discounts;
        private long merchandiseTaxable;
        private long shipping;
        private long codFee;
        private long tax;
        private long captured;
        private long codCollected;
        private long successfulRefund;
        private long recognizedProductRefund;
        private long cancelledUnrefunded;
        private long refundedUnits;
        private int sourceEventCount;

        private void accept(CommerceEventRecord e) {
            sourceEventCount = Math.incrementExact(sourceEventCount);
            switch (e.eventType()) {
                case ORDER_CONFIRMED -> acceptOrderConfirmed(e);
                case REPLACEMENT_ORDER_CONFIRMED -> replacements = Math.incrementExact(replacements);
                case PAYMENT_CAPTURED -> captured = Math.addExact(captured, e.capturedAmountPaise());
                case COD_COLLECTED -> codCollected = Math.addExact(codCollected, e.codCollectedPaise());
                case ORDER_CANCELLED -> acceptCancelled(e);
                case REFUND_SUCCEEDED -> acceptRefund(e);
                case NON_FINANCIAL_LIFECYCLE -> {
                    // Audited non-financial lifecycle records do not contribute to KPIs.
                }
            }
        }

        private void acceptOrderConfirmed(CommerceEventRecord e) {
            eligibleOrders = Math.incrementExact(eligibleOrders);
            if ("PREPAID".equals(e.paymentMethod())) {
                prepaidOrders = Math.incrementExact(prepaidOrders);
            } else if ("COD".equals(e.paymentMethod())) {
                codOrders = Math.incrementExact(codOrders);
            }
            unitsSold = Math.addExact(unitsSold, e.unitsQty());
            gmv = Math.addExact(gmv, e.subtotalPaise());
            grossSales = Math.addExact(grossSales, e.grandTotalPaise());
            discounts = Math.addExact(discounts, e.discountPaise());
            merchandiseTaxable = Math.addExact(merchandiseTaxable, e.merchandiseTaxablePaise());
            shipping = Math.addExact(shipping, e.shippingPaise());
            codFee = Math.addExact(codFee, e.codFeePaise());
            tax = Math.addExact(tax, e.taxPaise());
        }

        private void acceptCancelled(CommerceEventRecord e) {
            if (e.fullOrderCancelled()) {
                cancelledOrders = Math.incrementExact(cancelledOrders);
            }
            cancelledUnrefunded = Math.addExact(cancelledUnrefunded, e.cancelledUnrefundedProductPaise());
        }

        private void acceptRefund(CommerceEventRecord e) {
            refunds = Math.incrementExact(refunds);
            successfulRefund = Math.addExact(successfulRefund, e.refundAmountPaise());
            recognizedProductRefund = Math.addExact(recognizedProductRefund, e.productRefundPaise());
            refundedUnits = Math.addExact(refundedUnits, e.unitsQty());
        }

        private BucketSummary toSummary() {
            long netSales = Math.subtractExact(
                    Math.subtractExact(merchandiseTaxable, recognizedProductRefund), cancelledUnrefunded);
            return new BucketSummary(
                    eligibleOrders,
                    prepaidOrders,
                    codOrders,
                    replacements,
                    cancelledOrders,
                    refunds,
                    unitsSold,
                    gmv,
                    grossSales,
                    discounts,
                    merchandiseTaxable,
                    shipping,
                    codFee,
                    tax,
                    captured,
                    codCollected,
                    successfulRefund,
                    recognizedProductRefund,
                    cancelledUnrefunded,
                    netSales,
                    refundedUnits,
                    sourceEventCount);
        }
    }
}
