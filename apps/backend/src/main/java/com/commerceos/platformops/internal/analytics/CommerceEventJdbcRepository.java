package com.commerceos.platformops.internal.analytics;

import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only JDBC repository for normalized {@code public.commerce_events} protected by PostgreSQL
 * {@code FORCE ROW LEVEL SECURITY}, unique {@code (tenant_id, event_id)} and {@code (tenant_id, dedup_key)},
 * and transactional dirty-bucket watermark tracking for UTC and {@code Asia/Kolkata} rollups.
 */
@Repository
public class CommerceEventJdbcRepository {

    public static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private static final String COLUMNS = """
            id, tenant_id, event_id, source_outbox_id, dedup_key, event_type, source_event_type,
            schema_version, source_kind, aggregate_type, aggregate_id, order_id, reference_id,
            payment_method, is_test, eligible_for_metrics, exclusion_reason, currency,
            subtotal_paise, discount_paise, shipping_paise, cod_fee_paise, tax_paise,
            merchandise_taxable_paise, grand_total_paise, captured_amount_paise,
            cod_collected_paise, refund_amount_paise, product_refund_paise,
            cancelled_unrefunded_product_paise, units_qty, full_order_cancelled,
            occurred_at, ingested_at, facts_payload::text AS facts_payload_json
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CommerceEventJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    /**
     * Inserts a normalized event idempotently using database unique constraints on
     * {@code (tenant_id, event_id)} and {@code (tenant_id, dedup_key)}, bumping both UTC and
     * {@code Asia/Kolkata} aggregation watermarks only when a new metric-eligible row is written.
     *
     * @return true if inserted as a new analytical fact, false if deduplicated cleanly
     */
    public boolean insertIdempotent(CommerceEventRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(record.tenantId());

        Optional<UUID> inserted = jdbcClient
                .sql("""
                        INSERT INTO public.commerce_events (
                            id, tenant_id, event_id, source_outbox_id, dedup_key, event_type, source_event_type,
                            schema_version, source_kind, aggregate_type, aggregate_id, order_id, reference_id,
                            payment_method, is_test, eligible_for_metrics, exclusion_reason, currency,
                            subtotal_paise, discount_paise, shipping_paise, cod_fee_paise, tax_paise,
                            merchandise_taxable_paise, grand_total_paise, captured_amount_paise,
                            cod_collected_paise, refund_amount_paise, product_refund_paise,
                            cancelled_unrefunded_product_paise, units_qty, full_order_cancelled,
                            occurred_at, ingested_at, facts_payload
                        ) VALUES (
                            :id, :tenantId, :eventId, :sourceOutboxId, :dedupKey, :eventType, :sourceEventType,
                            :schemaVersion, :sourceKind, :aggregateType, :aggregateId, :orderId, :referenceId,
                            :paymentMethod, :isTest, :eligibleForMetrics, :exclusionReason, :currency,
                            :subtotalPaise, :discountPaise, :shippingPaise, :codFeePaise, :taxPaise,
                            :merchandiseTaxablePaise, :grandTotalPaise, :capturedAmountPaise,
                            :codCollectedPaise, :refundAmountPaise, :productRefundPaise,
                            :cancelledUnrefundedProductPaise, :unitsQty, :fullOrderCancelled,
                            :occurredAt, :ingestedAt, cast(:factsPayload as jsonb)
                        )
                        ON CONFLICT DO NOTHING
                        RETURNING id
                        """)
                .param("id", record.id())
                .param("tenantId", record.tenantId())
                .param("eventId", record.eventId())
                .param("sourceOutboxId", record.sourceOutboxId())
                .param("dedupKey", record.dedupKey())
                .param("eventType", record.eventType().name())
                .param("sourceEventType", record.sourceEventType())
                .param("schemaVersion", record.schemaVersion())
                .param("sourceKind", record.sourceKind())
                .param("aggregateType", record.aggregateType())
                .param("aggregateId", record.aggregateId())
                .param("orderId", record.orderId())
                .param("referenceId", record.referenceId())
                .param("paymentMethod", record.paymentMethod())
                .param("isTest", record.testOrder())
                .param("eligibleForMetrics", record.eligibleForMetrics())
                .param("exclusionReason", record.exclusionReason())
                .param("currency", record.currency())
                .param("subtotalPaise", record.subtotalPaise())
                .param("discountPaise", record.discountPaise())
                .param("shippingPaise", record.shippingPaise())
                .param("codFeePaise", record.codFeePaise())
                .param("taxPaise", record.taxPaise())
                .param("merchandiseTaxablePaise", record.merchandiseTaxablePaise())
                .param("grandTotalPaise", record.grandTotalPaise())
                .param("capturedAmountPaise", record.capturedAmountPaise())
                .param("codCollectedPaise", record.codCollectedPaise())
                .param("refundAmountPaise", record.refundAmountPaise())
                .param("productRefundPaise", record.productRefundPaise())
                .param("cancelledUnrefundedProductPaise", record.cancelledUnrefundedProductPaise())
                .param("unitsQty", record.unitsQty())
                .param("fullOrderCancelled", record.fullOrderCancelled())
                .param("occurredAt", toUtcOffset(record.occurredAt()))
                .param("ingestedAt", toUtcOffset(record.ingestedAt()))
                .param("factsPayload", record.factsPayloadJson())
                .query(UUID.class)
                .optional();

        if (inserted.isEmpty()) {
            return false;
        }

        if (!record.testOrder() && record.eligibleForMetrics()) {
            LocalDate utcDay = record.occurredAt().atZone(ZoneOffset.UTC).toLocalDate();
            LocalDate istDay = record.occurredAt().atZone(IST_ZONE).toLocalDate();
            markBucketDirty(record.tenantId(), utcDay, "UTC", record.ingestedAt());
            markBucketDirty(record.tenantId(), istDay, "Asia/Kolkata", record.ingestedAt());
        }
        return true;
    }

    public List<CommerceEventRecord> findByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.commerce_events WHERE tenant_id = :tenantId AND order_id = :orderId"
                        + " ORDER BY occurred_at ASC, id ASC")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public List<CommerceEventRecord> listByTenant(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.commerce_events WHERE tenant_id = :tenantId"
                        + " ORDER BY occurred_at ASC, id ASC")
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public Optional<CommerceEventRecord> findByDedupKey(UUID tenantId, String dedupKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.commerce_events WHERE tenant_id = :tenantId AND dedup_key = :dedupKey")
                .param("tenantId", tenantId)
                .param("dedupKey", dedupKey)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    private void markBucketDirty(UUID tenantId, LocalDate metricDay, String timezone, Instant now) {
        OffsetDateTime ts = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.analytics_bucket_watermarks (
                            id, tenant_id, metric_day, timezone, dirty_seq, aggregated_seq,
                            last_aggregated_at, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :metricDay, :timezone, 1, 0, NULL, :now, :now
                        )
                        ON CONFLICT (tenant_id, metric_day, timezone) DO UPDATE
                            SET dirty_seq = public.analytics_bucket_watermarks.dirty_seq + 1,
                                updated_at = EXCLUDED.updated_at
                        """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("metricDay", metricDay)
                .param("timezone", timezone)
                .param("now", ts)
                .update();
    }

    private static CommerceEventRecord mapRow(ResultSet rs) throws SQLException {
        return new CommerceEventRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getObject("source_outbox_id", UUID.class),
                rs.getString("dedup_key"),
                CommerceEventType.valueOf(rs.getString("event_type")),
                rs.getString("source_event_type"),
                rs.getInt("schema_version"),
                rs.getString("source_kind"),
                rs.getString("aggregate_type"),
                rs.getString("aggregate_id"),
                rs.getObject("order_id", UUID.class),
                rs.getString("reference_id"),
                rs.getString("payment_method"),
                rs.getBoolean("is_test"),
                rs.getBoolean("eligible_for_metrics"),
                rs.getString("exclusion_reason"),
                rs.getString("currency").trim(),
                rs.getLong("subtotal_paise"),
                rs.getLong("discount_paise"),
                rs.getLong("shipping_paise"),
                rs.getLong("cod_fee_paise"),
                rs.getLong("tax_paise"),
                rs.getLong("merchandise_taxable_paise"),
                rs.getLong("grand_total_paise"),
                rs.getLong("captured_amount_paise"),
                rs.getLong("cod_collected_paise"),
                rs.getLong("refund_amount_paise"),
                rs.getLong("product_refund_paise"),
                rs.getLong("cancelled_unrefunded_product_paise"),
                rs.getInt("units_qty"),
                rs.getBoolean("full_order_cancelled"),
                toInstant(rs.getObject("occurred_at", OffsetDateTime.class)),
                toInstant(rs.getObject("ingested_at", OffsetDateTime.class)),
                rs.getString("facts_payload_json"));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
