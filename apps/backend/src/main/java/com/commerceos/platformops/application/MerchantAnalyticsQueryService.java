package com.commerceos.platformops.application;

import com.commerceos.platformops.application.MerchantAnalyticsDtos.AnalyticsDailyPoint;
import com.commerceos.platformops.application.MerchantAnalyticsDtos.AnalyticsFreshness;
import com.commerceos.platformops.application.MerchantAnalyticsDtos.AnalyticsKpiSummary;
import com.commerceos.platformops.application.MerchantAnalyticsDtos.AnalyticsMetricFocus;
import com.commerceos.platformops.application.MerchantAnalyticsDtos.MerchantAnalyticsResponse;
import com.commerceos.platformops.internal.analytics.AnalyticsProperties;
import com.commerceos.platformops.internal.analytics.AnalyticsTimezone;
import com.commerceos.platformops.internal.analytics.DailyMetricAggregationPolicy;
import com.commerceos.platformops.internal.analytics.DailyMetricRecord;
import com.commerceos.platformops.internal.analytics.DailyMetricsJdbcRepository;
import com.commerceos.platformops.internal.analytics.DailyMetricsJdbcRepository.BucketFreshness;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * RBAC-enforced merchant analytics query service reading strictly from materialized
 * {@code public.daily_metrics} and {@code public.analytics_bucket_watermarks} under {@code FORCE RLS}.
 */
@Service
public class MerchantAnalyticsQueryService {

    private static final int DEFAULT_WINDOW_DAYS = 30;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final DailyMetricsJdbcRepository dailyMetricsRepository;
    private final AnalyticsProperties analyticsProperties;
    private final UsageQuotaPort usageQuotaPort;
    private final Clock clock;

    public MerchantAnalyticsQueryService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            DailyMetricsJdbcRepository dailyMetricsRepository,
            AnalyticsProperties analyticsProperties,
            UsageQuotaPort usageQuotaPort,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.dailyMetricsRepository =
                Objects.requireNonNull(dailyMetricsRepository, "dailyMetricsRepository must not be null");
        this.analyticsProperties = Objects.requireNonNull(analyticsProperties, "analyticsProperties must not be null");
        this.usageQuotaPort = Objects.requireNonNull(usageQuotaPort, "usageQuotaPort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public MerchantAnalyticsResponse getMerchantAnalytics(
            AuthenticatedActor actor,
            UUID tenantId,
            LocalDate startDate,
            LocalDate endDate,
            String timezoneParam,
            String currencyParam,
            String metricParam) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.FINANCE_EXPORT);

        AnalyticsTimezone timezone = validateTimezone(timezoneParam);
        String currency = validateCurrency(currencyParam);
        AnalyticsMetricFocus metricFocus = validateMetricFocus(metricParam);
        DateWindow window = validateDateWindow(startDate, endDate, timezone);
        usageQuotaPort.enforceAnalyticsRetentionWindow(tenantId, window.startDate(), window.endDate());
        int definitionVersion = analyticsProperties.defaultDefinitionVersion();

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<DailyMetricRecord> rows = dailyMetricsRepository.findDailyMetrics(
                    tenantId, timezone, window.startDate(), window.endDate(), definitionVersion, currency);
            BucketFreshness rawFreshness = dailyMetricsRepository.findFreshness(tenantId, timezone);

            List<AnalyticsDailyPoint> dailyTrend = rows.stream()
                    .map(MerchantAnalyticsQueryService::toDailyPoint)
                    .toList();
            AnalyticsKpiSummary summary = reconcileSummaryFromDailyPoints(dailyTrend);
            AnalyticsFreshness freshness = new AnalyticsFreshness(
                    rawFreshness.lastAggregatedAt(),
                    rawFreshness.pendingDirtyBuckets(),
                    rawFreshness.pendingDirtyBuckets() == 0);

            return new MerchantAnalyticsResponse(
                    tenantId,
                    window.startDate(),
                    window.endDate(),
                    timezone.zoneName(),
                    definitionVersion,
                    currency,
                    metricFocus.name(),
                    DailyMetricAggregationPolicy.NET_SALES_FORMULA,
                    freshness,
                    summary,
                    dailyTrend);
        });
    }

    private AnalyticsTimezone validateTimezone(String timezoneParam) {
        try {
            return AnalyticsTimezone.fromZoneName(timezoneParam);
        } catch (CommerceOsException ex) {
            throw CommerceOsException.validationFailed(
                    "Invalid analytics timezone.",
                    List.of(new FieldViolation("/timezone", ex.getMessage(), "UNSUPPORTED_TIMEZONE")));
        }
    }

    private DateWindow validateDateWindow(LocalDate startDate, LocalDate endDate, AnalyticsTimezone timezone) {
        LocalDate resolvedEnd = endDate != null ? endDate : timezone.dayOf(clock.instant());
        LocalDate resolvedStart = startDate != null ? startDate : resolvedEnd.minusDays(DEFAULT_WINDOW_DAYS - 1L);
        if (resolvedStart.isAfter(resolvedEnd)) {
            throw CommerceOsException.validationFailed(
                    "Invalid analytics date range.",
                    List.of(new FieldViolation("/startDate", "startDate must not be after endDate.", "INVALID_RANGE")));
        }
        long inclusiveDays = ChronoUnit.DAYS.between(resolvedStart, resolvedEnd) + 1L;
        if (inclusiveDays > analyticsProperties.maxQueryDays()) {
            throw CommerceOsException.validationFailed(
                    "Analytics date window exceeds limit.",
                    List.of(new FieldViolation(
                            "/endDate",
                            "Date range exceeds maximum allowed window of "
                                    + analyticsProperties.maxQueryDays()
                                    + " days.",
                            "RANGE_TOO_LARGE")));
        }
        return new DateWindow(resolvedStart, resolvedEnd);
    }

    private static String validateCurrency(String currencyParam) {
        if (currencyParam == null || currencyParam.isBlank()) {
            return DailyMetricAggregationPolicy.DEFAULT_CURRENCY;
        }
        String normalized = currencyParam.trim().toUpperCase(Locale.ROOT);
        if (!DailyMetricAggregationPolicy.DEFAULT_CURRENCY.equals(normalized)) {
            throw CommerceOsException.validationFailed(
                    "Unsupported analytics currency.",
                    List.of(new FieldViolation(
                            "/currency",
                            "Unsupported analytics currency '" + normalized + "'; expected INR.",
                            "UNSUPPORTED_CURRENCY")));
        }
        return normalized;
    }

    private static AnalyticsMetricFocus validateMetricFocus(String metricParam) {
        try {
            return AnalyticsMetricFocus.fromParam(metricParam);
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.validationFailed(
                    "Unsupported analytics metric focus.",
                    List.of(new FieldViolation("/metric", ex.getMessage(), "UNSUPPORTED_METRIC")));
        }
    }

    private static AnalyticsDailyPoint toDailyPoint(DailyMetricRecord r) {
        return new AnalyticsDailyPoint(
                r.metricDay(),
                r.eligibleOrderCount(),
                r.prepaidOrderCount(),
                r.codOrderCount(),
                r.replacementOrderCount(),
                r.cancelledOrderCount(),
                r.refundCount(),
                r.unitsSold(),
                r.grossMerchandiseValuePaise(),
                r.grossSalesPaise(),
                r.discountsPaise(),
                r.merchandiseTaxablePaise(),
                r.shippingPaise(),
                r.codFeePaise(),
                r.taxPaise(),
                r.capturedPaymentPaise(),
                r.codCollectedPaise(),
                r.successfulRefundPaise(),
                r.recognizedProductRefundPaise(),
                r.cancelledUnrefundedProductPaise(),
                r.netSalesPaise(),
                r.sourceEventCount(),
                r.lastAggregatedAt());
    }

    private static AnalyticsKpiSummary reconcileSummaryFromDailyPoints(List<AnalyticsDailyPoint> points) {
        if (points.isEmpty()) {
            return AnalyticsKpiSummary.empty();
        }
        SummaryAccumulator acc = new SummaryAccumulator();
        for (AnalyticsDailyPoint point : points) {
            acc.add(point);
        }
        return acc.build();
    }

    private record DateWindow(LocalDate startDate, LocalDate endDate) {}

    private static final class SummaryAccumulator {
        private int eligibleOrderCount;
        private int prepaidOrderCount;
        private int codOrderCount;
        private int replacementOrderCount;
        private int cancelledOrderCount;
        private int refundCount;
        private int unitsSold;
        private long grossMerchandiseValuePaise;
        private long grossSalesPaise;
        private long discountsPaise;
        private long merchandiseTaxablePaise;
        private long shippingPaise;
        private long codFeePaise;
        private long taxPaise;
        private long capturedPaymentPaise;
        private long codCollectedPaise;
        private long successfulRefundPaise;
        private long recognizedProductRefundPaise;
        private long cancelledUnrefundedProductPaise;
        private long netSalesPaise;
        private int sourceEventCount;

        private void add(AnalyticsDailyPoint p) {
            eligibleOrderCount = Math.addExact(eligibleOrderCount, p.eligibleOrderCount());
            prepaidOrderCount = Math.addExact(prepaidOrderCount, p.prepaidOrderCount());
            codOrderCount = Math.addExact(codOrderCount, p.codOrderCount());
            replacementOrderCount = Math.addExact(replacementOrderCount, p.replacementOrderCount());
            cancelledOrderCount = Math.addExact(cancelledOrderCount, p.cancelledOrderCount());
            refundCount = Math.addExact(refundCount, p.refundCount());
            unitsSold = Math.addExact(unitsSold, p.unitsSold());
            grossMerchandiseValuePaise = Math.addExact(grossMerchandiseValuePaise, p.grossMerchandiseValuePaise());
            grossSalesPaise = Math.addExact(grossSalesPaise, p.grossSalesPaise());
            discountsPaise = Math.addExact(discountsPaise, p.discountsPaise());
            merchandiseTaxablePaise = Math.addExact(merchandiseTaxablePaise, p.merchandiseTaxablePaise());
            shippingPaise = Math.addExact(shippingPaise, p.shippingPaise());
            codFeePaise = Math.addExact(codFeePaise, p.codFeePaise());
            taxPaise = Math.addExact(taxPaise, p.taxPaise());
            capturedPaymentPaise = Math.addExact(capturedPaymentPaise, p.capturedPaymentPaise());
            codCollectedPaise = Math.addExact(codCollectedPaise, p.codCollectedPaise());
            successfulRefundPaise = Math.addExact(successfulRefundPaise, p.successfulRefundPaise());
            recognizedProductRefundPaise =
                    Math.addExact(recognizedProductRefundPaise, p.recognizedProductRefundPaise());
            cancelledUnrefundedProductPaise =
                    Math.addExact(cancelledUnrefundedProductPaise, p.cancelledUnrefundedProductPaise());
            netSalesPaise = Math.addExact(netSalesPaise, p.netSalesPaise());
            sourceEventCount = Math.addExact(sourceEventCount, p.sourceEventCount());
        }

        private AnalyticsKpiSummary build() {
            long avgGross = eligibleOrderCount > 0 ? grossSalesPaise / eligibleOrderCount : 0L;
            long avgMerchandise = eligibleOrderCount > 0 ? merchandiseTaxablePaise / eligibleOrderCount : 0L;
            return new AnalyticsKpiSummary(
                    eligibleOrderCount,
                    prepaidOrderCount,
                    codOrderCount,
                    replacementOrderCount,
                    cancelledOrderCount,
                    refundCount,
                    unitsSold,
                    grossMerchandiseValuePaise,
                    grossSalesPaise,
                    discountsPaise,
                    merchandiseTaxablePaise,
                    shippingPaise,
                    codFeePaise,
                    taxPaise,
                    capturedPaymentPaise,
                    codCollectedPaise,
                    successfulRefundPaise,
                    recognizedProductRefundPaise,
                    cancelledUnrefundedProductPaise,
                    netSalesPaise,
                    avgGross,
                    avgMerchandise,
                    sourceEventCount);
        }
    }
}
