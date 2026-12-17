package com.commerceos.platformops.internal.analytics;

import com.commerceos.platformops.internal.analytics.DailyMetricAggregationPolicy.BucketSummary;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tenant-isolated PostgreSQL repository for {@code public.daily_metrics} and
 * {@code public.analytics_bucket_watermarks} executing deterministic locked bucket rollups over
 * half-open UTC intervals under {@code FORCE ROW LEVEL SECURITY}.
 */
@Repository
public class DailyMetricsJdbcRepository {

    private static final String DAILY_METRIC_COLUMNS = """
            id, tenant_id, metric_day, timezone, definition_version, currency,
            eligible_order_count, prepaid_order_count, cod_order_count, replacement_order_count,
            cancelled_order_count, refund_count, units_sold, gross_merchandise_value_paise,
            gross_sales_paise, discounts_paise, merchandise_taxable_paise, shipping_paise,
            cod_fee_paise, tax_paise, captured_payment_paise, cod_collected_paise,
            successful_refund_paise, recognized_product_refund_paise,
            cancelled_unrefunded_product_paise, net_sales_paise, metrics::text AS metrics_json,
            source_event_count, last_aggregated_at, version, created_at, updated_at
            """;

    private static final String AGGREGATE_EVENTS_SQL = """
            SELECT
                COALESCE(COUNT(*) FILTER (WHERE event_type = 'ORDER_CONFIRMED'), 0)::int
                    AS eligible_order_count,
                COALESCE(COUNT(*) FILTER (
                    WHERE event_type = 'ORDER_CONFIRMED' AND payment_method = 'PREPAID'), 0)::int
                    AS prepaid_order_count,
                COALESCE(COUNT(*) FILTER (
                    WHERE event_type = 'ORDER_CONFIRMED' AND payment_method = 'COD'), 0)::int
                    AS cod_order_count,
                COALESCE(COUNT(*) FILTER (WHERE event_type = 'REPLACEMENT_ORDER_CONFIRMED'), 0)::int
                    AS replacement_order_count,
                COALESCE(COUNT(*) FILTER (
                    WHERE event_type = 'ORDER_CANCELLED' AND full_order_cancelled = true), 0)::int
                    AS cancelled_order_count,
                COALESCE(COUNT(*) FILTER (WHERE event_type = 'REFUND_SUCCEEDED'), 0)::int
                    AS refund_count,
                COALESCE(SUM(units_qty) FILTER (WHERE event_type = 'ORDER_CONFIRMED'), 0)::bigint
                    AS units_sold,
                COALESCE(SUM(subtotal_paise) FILTER (WHERE event_type = 'ORDER_CONFIRMED'), 0)::bigint
                    AS gmv_paise,
                COALESCE(SUM(grand_total_paise) FILTER (WHERE event_type = 'ORDER_CONFIRMED'), 0)::bigint
                    AS gross_sales_paise,
                COALESCE(SUM(discount_paise) FILTER (WHERE event_type = 'ORDER_CONFIRMED'), 0)::bigint
                    AS discounts_paise,
                COALESCE(SUM(merchandise_taxable_paise) FILTER (WHERE event_type = 'ORDER_CONFIRMED'), 0)::bigint
                    AS merchandise_taxable_paise,
                COALESCE(SUM(shipping_paise) FILTER (WHERE event_type = 'ORDER_CONFIRMED'), 0)::bigint
                    AS shipping_paise,
                COALESCE(SUM(cod_fee_paise) FILTER (WHERE event_type = 'ORDER_CONFIRMED'), 0)::bigint
                    AS cod_fee_paise,
                COALESCE(SUM(tax_paise) FILTER (WHERE event_type = 'ORDER_CONFIRMED'), 0)::bigint
                    AS tax_paise,
                COALESCE(SUM(captured_amount_paise) FILTER (WHERE event_type = 'PAYMENT_CAPTURED'), 0)::bigint
                    AS captured_payment_paise,
                COALESCE(SUM(cod_collected_paise) FILTER (WHERE event_type = 'COD_COLLECTED'), 0)::bigint
                    AS cod_collected_paise,
                COALESCE(SUM(refund_amount_paise) FILTER (WHERE event_type = 'REFUND_SUCCEEDED'), 0)::bigint
                    AS successful_refund_paise,
                COALESCE(SUM(product_refund_paise) FILTER (WHERE event_type = 'REFUND_SUCCEEDED'), 0)::bigint
                    AS recognized_product_refund_paise,
                COALESCE(SUM(cancelled_unrefunded_product_paise)
                    FILTER (WHERE event_type = 'ORDER_CANCELLED'), 0)::bigint
                    AS cancelled_unrefunded_product_paise,
                COALESCE(SUM(units_qty) FILTER (WHERE event_type = 'REFUND_SUCCEEDED'), 0)::bigint
                    AS refunded_units_qty,
                COUNT(*)::int AS source_event_count
            FROM public.commerce_events
            WHERE tenant_id = :tenantId
              AND is_test = false
              AND eligible_for_metrics = true
              AND currency = :currency
              AND occurred_at >= :startUtc
              AND occurred_at < :endUtc
            """;

    private static final String UPSERT_DAILY_METRIC_SQL = """
            INSERT INTO public.daily_metrics (
                id, tenant_id, metric_day, timezone, definition_version, currency,
                eligible_order_count, prepaid_order_count, cod_order_count,
                replacement_order_count, cancelled_order_count, refund_count, units_sold,
                gross_merchandise_value_paise, gross_sales_paise, discounts_paise,
                merchandise_taxable_paise, shipping_paise, cod_fee_paise, tax_paise,
                captured_payment_paise, cod_collected_paise, successful_refund_paise,
                recognized_product_refund_paise, cancelled_unrefunded_product_paise,
                net_sales_paise, metrics, source_event_count, last_aggregated_at,
                version, created_at, updated_at
            ) VALUES (
                :id, :tenantId, :metricDay, :timezone, :definitionVersion, :currency,
                :eligibleOrderCount, :prepaidOrderCount, :codOrderCount,
                :replacementOrderCount, :cancelledOrderCount, :refundCount, :unitsSold,
                :grossMerchandiseValuePaise, :grossSalesPaise, :discountsPaise,
                :merchandiseTaxablePaise, :shippingPaise, :codFeePaise, :taxPaise,
                :capturedPaymentPaise, :codCollectedPaise, :successfulRefundPaise,
                :recognizedProductRefundPaise, :cancelledUnrefundedProductPaise,
                :netSalesPaise, cast(:metricsJson as jsonb), :sourceEventCount, :lastAggregatedAt,
                :version, :createdAt, :updatedAt
            )
            ON CONFLICT (tenant_id, metric_day, timezone, definition_version, currency) DO UPDATE SET
                eligible_order_count = EXCLUDED.eligible_order_count,
                prepaid_order_count = EXCLUDED.prepaid_order_count,
                cod_order_count = EXCLUDED.cod_order_count,
                replacement_order_count = EXCLUDED.replacement_order_count,
                cancelled_order_count = EXCLUDED.cancelled_order_count,
                refund_count = EXCLUDED.refund_count,
                units_sold = EXCLUDED.units_sold,
                gross_merchandise_value_paise = EXCLUDED.gross_merchandise_value_paise,
                gross_sales_paise = EXCLUDED.gross_sales_paise,
                discounts_paise = EXCLUDED.discounts_paise,
                merchandise_taxable_paise = EXCLUDED.merchandise_taxable_paise,
                shipping_paise = EXCLUDED.shipping_paise,
                cod_fee_paise = EXCLUDED.cod_fee_paise,
                tax_paise = EXCLUDED.tax_paise,
                captured_payment_paise = EXCLUDED.captured_payment_paise,
                cod_collected_paise = EXCLUDED.cod_collected_paise,
                successful_refund_paise = EXCLUDED.successful_refund_paise,
                recognized_product_refund_paise = EXCLUDED.recognized_product_refund_paise,
                cancelled_unrefunded_product_paise = EXCLUDED.cancelled_unrefunded_product_paise,
                net_sales_paise = EXCLUDED.net_sales_paise,
                metrics = EXCLUDED.metrics,
                source_event_count = EXCLUDED.source_event_count,
                last_aggregated_at = EXCLUDED.last_aggregated_at,
                version = public.daily_metrics.version + 1,
                updated_at = GREATEST(public.daily_metrics.created_at, EXCLUDED.updated_at)
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public DailyMetricsJdbcRepository(
            JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor, JsonMapper jsonMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public record DirtyBucketBatchOutcome(int utcBucketsAggregated, int istBucketsAggregated) {

        public int totalBuckets() {
            return utcBucketsAggregated + istBucketsAggregated;
        }
    }

    public record BucketFreshness(Instant lastAggregatedAt, int pendingDirtyBuckets) {}

    public DirtyBucketBatchOutcome aggregateDirtyBucketsForTenant(
            UUID tenantId, int batchSize, int definitionVersion, String currency, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (batchSize < 1 || batchSize > 500) {
            throw new IllegalArgumentException("batchSize must be between 1 and 500");
        }
        String resolvedCurrency = currency == null || currency.isBlank()
                ? DailyMetricAggregationPolicy.DEFAULT_CURRENCY
                : currency.trim();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            // Deterministic key ordering prevents AB-BA row-lock deadlocks across concurrent workers.
            List<DirtyWatermark> dirty = jdbcClient
                    .sql("""
                            SELECT id, metric_day, timezone, dirty_seq
                            FROM public.analytics_bucket_watermarks
                            WHERE tenant_id = :tenantId
                              AND dirty_seq > aggregated_seq
                            ORDER BY metric_day ASC, timezone ASC
                            LIMIT :batchSize
                            FOR UPDATE
                            """)
                    .param("tenantId", tenantId)
                    .param("batchSize", batchSize)
                    .query((rs, rowNum) -> new DirtyWatermark(
                            rs.getObject("id", UUID.class),
                            rs.getObject("metric_day", LocalDate.class),
                            AnalyticsTimezone.fromZoneName(rs.getString("timezone")),
                            rs.getLong("dirty_seq")))
                    .list();

            int utcCount = 0;
            int istCount = 0;
            for (DirtyWatermark wm : dirty) {
                recomputeAndUpsertBucket(
                        tenantId, wm.metricDay(), wm.timezone(), definitionVersion, resolvedCurrency, now);
                jdbcClient
                        .sql("""
                                UPDATE public.analytics_bucket_watermarks
                                SET aggregated_seq = :observedDirtySeq,
                                    last_aggregated_at = GREATEST(created_at, :now),
                                    updated_at = GREATEST(created_at, :now)
                                WHERE id = :watermarkId
                                  AND tenant_id = :tenantId
                                  AND aggregated_seq < :observedDirtySeq
                                """)
                        .param("observedDirtySeq", wm.dirtySeq())
                        .param("now", toUtcOffset(now))
                        .param("watermarkId", wm.id())
                        .param("tenantId", tenantId)
                        .update();
                if (wm.timezone() == AnalyticsTimezone.UTC) {
                    utcCount++;
                } else {
                    istCount++;
                }
            }
            return new DirtyBucketBatchOutcome(utcCount, istCount);
        });
    }

    public DailyMetricRecord recomputeBucket(
            UUID tenantId,
            LocalDate metricDay,
            AnalyticsTimezone timezone,
            int definitionVersion,
            String currency,
            Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(metricDay, "metricDay must not be null");
        Objects.requireNonNull(timezone, "timezone must not be null");
        Objects.requireNonNull(now, "now must not be null");
        String resolvedCurrency = currency == null || currency.isBlank()
                ? DailyMetricAggregationPolicy.DEFAULT_CURRENCY
                : currency.trim();
        return tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> recomputeAndUpsertBucket(
                        tenantId, metricDay, timezone, definitionVersion, resolvedCurrency, now));
    }

    public List<DailyMetricRecord> findDailyMetrics(
            UUID tenantId,
            AnalyticsTimezone timezone,
            LocalDate startDate,
            LocalDate endDate,
            int definitionVersion,
            String currency) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(timezone, "timezone must not be null");
        Objects.requireNonNull(startDate, "startDate must not be null");
        Objects.requireNonNull(endDate, "endDate must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return new ArrayList<>(jdbcClient
                .sql("SELECT " + DAILY_METRIC_COLUMNS
                        + " FROM public.daily_metrics"
                        + " WHERE tenant_id = :tenantId"
                        + "   AND timezone = :timezone"
                        + "   AND definition_version = :definitionVersion"
                        + "   AND currency = :currency"
                        + "   AND metric_day >= :startDate"
                        + "   AND metric_day <= :endDate"
                        + " ORDER BY metric_day ASC")
                .param("tenantId", tenantId)
                .param("timezone", timezone.zoneName())
                .param("definitionVersion", definitionVersion)
                .param("currency", currency)
                .param("startDate", startDate)
                .param("endDate", endDate)
                .query((rs, rowNum) -> mapDailyMetric(rs))
                .list());
    }

    public BucketFreshness findFreshness(UUID tenantId, AnalyticsTimezone timezone) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(timezone, "timezone must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT MAX(last_aggregated_at) AS max_last_aggregated_at,
                               COUNT(*) FILTER (WHERE dirty_seq > aggregated_seq)::int AS pending_dirty
                        FROM public.analytics_bucket_watermarks
                        WHERE tenant_id = :tenantId
                          AND timezone = :timezone
                        """)
                .param("tenantId", tenantId)
                .param("timezone", timezone.zoneName())
                .query((rs, rowNum) -> new BucketFreshness(
                        toInstant(rs.getObject("max_last_aggregated_at", OffsetDateTime.class)),
                        rs.getInt("pending_dirty")))
                .single();
    }

    public long findAggregatedWatermarkSum(
            UUID tenantId, AnalyticsTimezone timezone, LocalDate startDate, LocalDate endDate) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(timezone, "timezone must not be null");
        Objects.requireNonNull(startDate, "startDate must not be null");
        Objects.requireNonNull(endDate, "endDate must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT COALESCE(SUM(aggregated_seq), 0)::bigint
                        FROM public.analytics_bucket_watermarks
                        WHERE tenant_id = :tenantId
                          AND timezone = :timezone
                          AND metric_day >= :startDate
                          AND metric_day <= :endDate
                        """)
                .param("tenantId", tenantId)
                .param("timezone", timezone.zoneName())
                .param("startDate", startDate)
                .param("endDate", endDate)
                .query(Long.class)
                .single();
    }

    private DailyMetricRecord recomputeAndUpsertBucket(
            UUID tenantId,
            LocalDate metricDay,
            AnalyticsTimezone timezone,
            int definitionVersion,
            String currency,
            Instant now) {
        Instant startUtc = timezone.dayStartUtc(metricDay);
        Instant endUtc = timezone.nextDayStartUtc(metricDay);
        BucketSummary summary = jdbcClient
                .sql(AGGREGATE_EVENTS_SQL)
                .param("tenantId", tenantId)
                .param("currency", currency)
                .param("startUtc", toUtcOffset(startUtc))
                .param("endUtc", toUtcOffset(endUtc))
                .query((rs, rowNum) -> mapSummary(rs))
                .single();
        DailyMetricRecord record = DailyMetricAggregationPolicy.buildRecord(
                tenantId, metricDay, timezone, definitionVersion, currency, summary, now, jsonMapper);
        OffsetDateTime ts = toUtcOffset(now);
        jdbcClient
                .sql(UPSERT_DAILY_METRIC_SQL)
                .param("id", record.id())
                .param("tenantId", tenantId)
                .param("metricDay", metricDay)
                .param("timezone", timezone.zoneName())
                .param("definitionVersion", definitionVersion)
                .param("currency", currency)
                .param("eligibleOrderCount", record.eligibleOrderCount())
                .param("prepaidOrderCount", record.prepaidOrderCount())
                .param("codOrderCount", record.codOrderCount())
                .param("replacementOrderCount", record.replacementOrderCount())
                .param("cancelledOrderCount", record.cancelledOrderCount())
                .param("refundCount", record.refundCount())
                .param("unitsSold", record.unitsSold())
                .param("grossMerchandiseValuePaise", record.grossMerchandiseValuePaise())
                .param("grossSalesPaise", record.grossSalesPaise())
                .param("discountsPaise", record.discountsPaise())
                .param("merchandiseTaxablePaise", record.merchandiseTaxablePaise())
                .param("shippingPaise", record.shippingPaise())
                .param("codFeePaise", record.codFeePaise())
                .param("taxPaise", record.taxPaise())
                .param("capturedPaymentPaise", record.capturedPaymentPaise())
                .param("codCollectedPaise", record.codCollectedPaise())
                .param("successfulRefundPaise", record.successfulRefundPaise())
                .param("recognizedProductRefundPaise", record.recognizedProductRefundPaise())
                .param("cancelledUnrefundedProductPaise", record.cancelledUnrefundedProductPaise())
                .param("netSalesPaise", record.netSalesPaise())
                .param("metricsJson", record.metricsJson())
                .param("sourceEventCount", record.sourceEventCount())
                .param("lastAggregatedAt", ts)
                .param("version", record.version())
                .param("createdAt", ts)
                .param("updatedAt", ts)
                .update();
        return record;
    }

    private static BucketSummary mapSummary(ResultSet rs) throws SQLException {
        long merchandiseTaxable = rs.getLong("merchandise_taxable_paise");
        long recognizedProductRefund = rs.getLong("recognized_product_refund_paise");
        long cancelledUnrefunded = rs.getLong("cancelled_unrefunded_product_paise");
        long netSales = Math.subtractExact(
                Math.subtractExact(merchandiseTaxable, recognizedProductRefund), cancelledUnrefunded);
        return new BucketSummary(
                rs.getInt("eligible_order_count"),
                rs.getInt("prepaid_order_count"),
                rs.getInt("cod_order_count"),
                rs.getInt("replacement_order_count"),
                rs.getInt("cancelled_order_count"),
                rs.getInt("refund_count"),
                Math.toIntExact(rs.getLong("units_sold")),
                rs.getLong("gmv_paise"),
                rs.getLong("gross_sales_paise"),
                rs.getLong("discounts_paise"),
                merchandiseTaxable,
                rs.getLong("shipping_paise"),
                rs.getLong("cod_fee_paise"),
                rs.getLong("tax_paise"),
                rs.getLong("captured_payment_paise"),
                rs.getLong("cod_collected_paise"),
                rs.getLong("successful_refund_paise"),
                recognizedProductRefund,
                cancelledUnrefunded,
                netSales,
                rs.getLong("refunded_units_qty"),
                rs.getInt("source_event_count"));
    }

    private static DailyMetricRecord mapDailyMetric(ResultSet rs) throws SQLException {
        return new DailyMetricRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("metric_day", LocalDate.class),
                AnalyticsTimezone.fromZoneName(rs.getString("timezone")),
                rs.getInt("definition_version"),
                rs.getString("currency").trim(),
                rs.getInt("eligible_order_count"),
                rs.getInt("prepaid_order_count"),
                rs.getInt("cod_order_count"),
                rs.getInt("replacement_order_count"),
                rs.getInt("cancelled_order_count"),
                rs.getInt("refund_count"),
                rs.getInt("units_sold"),
                rs.getLong("gross_merchandise_value_paise"),
                rs.getLong("gross_sales_paise"),
                rs.getLong("discounts_paise"),
                rs.getLong("merchandise_taxable_paise"),
                rs.getLong("shipping_paise"),
                rs.getLong("cod_fee_paise"),
                rs.getLong("tax_paise"),
                rs.getLong("captured_payment_paise"),
                rs.getLong("cod_collected_paise"),
                rs.getLong("successful_refund_paise"),
                rs.getLong("recognized_product_refund_paise"),
                rs.getLong("cancelled_unrefunded_product_paise"),
                rs.getLong("net_sales_paise"),
                rs.getString("metrics_json"),
                rs.getInt("source_event_count"),
                toInstant(rs.getObject("last_aggregated_at", OffsetDateTime.class)),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private record DirtyWatermark(UUID id, LocalDate metricDay, AnalyticsTimezone timezone, long dirtySeq) {}
}
