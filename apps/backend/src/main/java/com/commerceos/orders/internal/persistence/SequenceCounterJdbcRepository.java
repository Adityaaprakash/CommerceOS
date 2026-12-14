package com.commerceos.orders.internal.persistence;

import com.commerceos.orders.domain.InvoiceNumber;
import com.commerceos.orders.domain.OrderNumber;
import com.commerceos.orders.domain.OrderSequenceType;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Concurrency-safe JDBC allocator for tenant-scoped {@code public.sequence_counters} separating
 * non-fiscal order display numbers from regulated GST invoice/credit-note sequences (ADR-009).
 */
@Repository
public class SequenceCounterJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public SequenceCounterJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public OrderNumber nextOrderDisplayNumber(UUID tenantId, int fiscalYear, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String series = Integer.toString(fiscalYear);
        OffsetDateTime utcNow = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        long allocated = jdbcClient
                .sql("""
                        INSERT INTO public.sequence_counters (
                            id, tenant_id, series_type, fiscal_series, next_number, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :seriesType, :fiscalSeries, 2, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, series_type, fiscal_series)
                        DO UPDATE SET
                            next_number = public.sequence_counters.next_number + 1,
                            updated_at = GREATEST(public.sequence_counters.updated_at, EXCLUDED.updated_at)
                        RETURNING next_number - 1
                        """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("seriesType", OrderSequenceType.ORDER.name())
                .param("fiscalSeries", series)
                .param("createdAt", utcNow)
                .param("updatedAt", utcNow)
                .query(Long.class)
                .single();
        return OrderNumber.format(fiscalYear, allocated);
    }

    public InvoiceNumber nextInvoiceNumber(UUID tenantId, String fiscalSeries, Instant now) {
        return InvoiceNumber.formatInvoice(
                fiscalSeries.trim().toUpperCase(java.util.Locale.ROOT),
                allocateSeriesNumber(tenantId, OrderSequenceType.INVOICE, fiscalSeries, now));
    }

    public InvoiceNumber nextCreditNoteNumber(UUID tenantId, String fiscalSeries, Instant now) {
        return InvoiceNumber.formatCreditNote(
                fiscalSeries.trim().toUpperCase(java.util.Locale.ROOT),
                allocateSeriesNumber(tenantId, OrderSequenceType.CREDIT_NOTE, fiscalSeries, now));
    }

    private long allocateSeriesNumber(UUID tenantId, OrderSequenceType seriesType, String fiscalSeries, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(seriesType, "seriesType must not be null");
        Objects.requireNonNull(fiscalSeries, "fiscalSeries must not be null");
        Objects.requireNonNull(now, "now must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String series = fiscalSeries.trim().toUpperCase(java.util.Locale.ROOT);
        OffsetDateTime utcNow = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        INSERT INTO public.sequence_counters (
                            id, tenant_id, series_type, fiscal_series, next_number, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :seriesType, :fiscalSeries, 2, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, series_type, fiscal_series)
                        DO UPDATE SET
                            next_number = public.sequence_counters.next_number + 1,
                            updated_at = GREATEST(public.sequence_counters.updated_at, EXCLUDED.updated_at)
                        RETURNING next_number - 1
                        """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("seriesType", seriesType.name())
                .param("fiscalSeries", series)
                .param("createdAt", utcNow)
                .param("updatedAt", utcNow)
                .query(Long.class)
                .single();
    }

    public Optional<Long> findNextNumber(UUID tenantId, OrderSequenceType seriesType, String fiscalSeries) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(seriesType, "seriesType must not be null");
        Objects.requireNonNull(fiscalSeries, "fiscalSeries must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT next_number
                        FROM public.sequence_counters
                        WHERE tenant_id = :tenantId
                          AND series_type = :seriesType
                          AND fiscal_series = :fiscalSeries
                        """)
                .param("tenantId", tenantId)
                .param("seriesType", seriesType.name())
                .param("fiscalSeries", fiscalSeries)
                .query(Long.class)
                .optional();
    }
}
