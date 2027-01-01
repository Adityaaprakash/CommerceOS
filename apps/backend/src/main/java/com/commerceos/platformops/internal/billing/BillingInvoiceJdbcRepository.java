package com.commerceos.platformops.internal.billing;

import com.commerceos.platformops.application.BillingInterval;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Tenant-scoped JDBC repository for immutable B2B SaaS {@code public.billing_invoices}
 * ({@code FORCE RLS}) and atomic global {@code public.platform_invoice_sequences}.
 */
@Repository
public class BillingInvoiceJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, subscription_id, invoice_number, fiscal_series, external_invoice_id,
            provider, provider_payment_id, plan_code, plan_version, billing_interval,
            period_start, period_end, currency, base_amount_paise, tax_rate_bps,
            cgst_paise, sgst_paise, igst_paise, tax_paise, total_amount_paise,
            supply_type, seller_legal_name, seller_gstin, seller_state_code,
            merchant_legal_name, merchant_gstin, place_of_supply, sac_code,
            gst_provisional, state, snapshot_json::text AS snapshot_json, object_key,
            issued_at, paid_at, created_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public BillingInvoiceJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record BillingInvoiceRecord(
            UUID id,
            UUID tenantId,
            UUID subscriptionId,
            String invoiceNumber,
            String fiscalSeries,
            String externalInvoiceId,
            String provider,
            String providerPaymentId,
            String planCode,
            int planVersion,
            BillingInterval billingInterval,
            Instant periodStart,
            Instant periodEnd,
            String currency,
            long baseAmountPaise,
            int taxRateBps,
            long cgstPaise,
            long sgstPaise,
            long igstPaise,
            long taxPaise,
            long totalAmountPaise,
            String supplyType,
            String sellerLegalName,
            String sellerGstin,
            String sellerStateCode,
            String merchantLegalName,
            String merchantGstin,
            String placeOfSupply,
            String sacCode,
            boolean gstProvisional,
            String state,
            String snapshotJson,
            String objectKey,
            Instant issuedAt,
            Instant paidAt,
            Instant createdAt) {}

    public long allocateNextSequenceInTx(String fiscalSeries, Instant now) {
        jdbcClient
                .sql("""
                        INSERT INTO public.platform_invoice_sequences (fiscal_series, next_number, updated_at)
                        VALUES (:series, 1, :now)
                        ON CONFLICT (fiscal_series) DO NOTHING
                        """)
                .param("series", fiscalSeries)
                .param("now", toUtc(now))
                .update();
        Long current = jdbcClient
                .sql("SELECT next_number FROM public.platform_invoice_sequences"
                        + " WHERE fiscal_series = :series FOR UPDATE")
                .param("series", fiscalSeries)
                .query(Long.class)
                .single();
        jdbcClient
                .sql("UPDATE public.platform_invoice_sequences"
                        + " SET next_number = next_number + 1, updated_at = :now"
                        + " WHERE fiscal_series = :series")
                .param("now", toUtc(now))
                .param("series", fiscalSeries)
                .update();
        return current;
    }

    public Optional<BillingInvoiceRecord> findExistingByExternalIdOrCycle(
            UUID tenantId, UUID subscriptionId, String externalInvoiceId, Instant periodStart, Instant periodEnd) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.billing_invoices"
                        + " WHERE tenant_id = :tenantId"
                        + " AND (external_invoice_id = :extId"
                        + " OR (subscription_id = :subId AND period_start = :pStart AND period_end = :pEnd))"
                        + " LIMIT 1")
                .param("tenantId", tenantId)
                .param("extId", externalInvoiceId)
                .param("subId", subscriptionId)
                .param("pStart", toUtc(periodStart))
                .param("pEnd", toUtc(periodEnd))
                .query(BillingInvoiceJdbcRepository::mapRow)
                .optional();
    }

    public Optional<BillingInvoiceRecord> insertIdempotentlyInTx(BillingInvoiceRecord inv) {
        tenantTxExecutor.bindCurrentTransactionToTenant(inv.tenantId());
        return jdbcClient
                .sql("""
                        INSERT INTO public.billing_invoices (
                            id, tenant_id, subscription_id, invoice_number, fiscal_series,
                            external_invoice_id, provider, provider_payment_id, plan_code, plan_version,
                            billing_interval, period_start, period_end, currency,
                            base_amount_paise, tax_rate_bps, cgst_paise, sgst_paise, igst_paise,
                            tax_paise, total_amount_paise, supply_type,
                            seller_legal_name, seller_gstin, seller_state_code,
                            merchant_legal_name, merchant_gstin, place_of_supply, sac_code,
                            gst_provisional, state, snapshot_json, object_key,
                            issued_at, paid_at, created_at
                        ) VALUES (
                            :id, :tenantId, :subId, :invNum, :series,
                            :extId, :provider, :payId, :planCode, :planVer,
                            :interval, :pStart, :pEnd, :currency,
                            :base, :taxBps, :cgst, :sgst, :igst,
                            :tax, :total, :supplyType,
                            :sellerName, :sellerGstin, :sellerState,
                            :merchName, :merchGstin, :pos, :sac,
                            :provisional, :state, CAST(:snapshot AS jsonb), NULL,
                            :issuedAt, :paidAt, :createdAt
                        )
                        ON CONFLICT DO NOTHING
                        RETURNING
                        """ + COLUMNS)
                .param("id", inv.id())
                .param("tenantId", inv.tenantId())
                .param("subId", inv.subscriptionId())
                .param("invNum", inv.invoiceNumber())
                .param("series", inv.fiscalSeries())
                .param("extId", inv.externalInvoiceId())
                .param("provider", inv.provider())
                .param("payId", inv.providerPaymentId())
                .param("planCode", inv.planCode())
                .param("planVer", inv.planVersion())
                .param("interval", inv.billingInterval().name())
                .param("pStart", toUtc(inv.periodStart()))
                .param("pEnd", toUtc(inv.periodEnd()))
                .param("currency", inv.currency())
                .param("base", inv.baseAmountPaise())
                .param("taxBps", inv.taxRateBps())
                .param("cgst", inv.cgstPaise())
                .param("sgst", inv.sgstPaise())
                .param("igst", inv.igstPaise())
                .param("tax", inv.taxPaise())
                .param("total", inv.totalAmountPaise())
                .param("supplyType", inv.supplyType())
                .param("sellerName", inv.sellerLegalName())
                .param("sellerGstin", inv.sellerGstin())
                .param("sellerState", inv.sellerStateCode())
                .param("merchName", inv.merchantLegalName())
                .param("merchGstin", inv.merchantGstin())
                .param("pos", inv.placeOfSupply())
                .param("sac", inv.sacCode())
                .param("provisional", inv.gstProvisional())
                .param("state", inv.state())
                .param("snapshot", inv.snapshotJson())
                .param("issuedAt", toUtc(inv.issuedAt()))
                .param("paidAt", toUtc(inv.paidAt()))
                .param("createdAt", toUtc(inv.createdAt()))
                .query(BillingInvoiceJdbcRepository::mapRow)
                .optional();
    }

    public int attachObjectKeyOnceInTx(UUID tenantId, UUID invoiceId, String objectKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("UPDATE public.billing_invoices"
                        + " SET object_key = :key"
                        + " WHERE tenant_id = :tenantId AND id = :id AND object_key IS NULL")
                .param("key", objectKey)
                .param("tenantId", tenantId)
                .param("id", invoiceId)
                .update();
    }

    public List<BillingInvoiceRecord> listByTenant(UUID tenantId, int limit) {
        int capped = Math.max(1, Math.min(limit, 50));
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.billing_invoices"
                        + " WHERE tenant_id = :tenantId"
                        + " ORDER BY issued_at DESC, id DESC LIMIT :limit")
                .param("tenantId", tenantId)
                .param("limit", capped)
                .query(BillingInvoiceJdbcRepository::mapRow)
                .list();
    }

    public Optional<BillingInvoiceRecord> findById(UUID tenantId, UUID invoiceId) {
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.billing_invoices WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", invoiceId)
                .query(BillingInvoiceJdbcRepository::mapRow)
                .optional();
    }

    private static BillingInvoiceRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new BillingInvoiceRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("subscription_id", UUID.class),
                rs.getString("invoice_number"),
                rs.getString("fiscal_series"),
                rs.getString("external_invoice_id"),
                rs.getString("provider"),
                rs.getString("provider_payment_id"),
                rs.getString("plan_code"),
                rs.getInt("plan_version"),
                BillingInterval.parse(rs.getString("billing_interval")),
                toInstant(rs.getObject("period_start", OffsetDateTime.class)),
                toInstant(rs.getObject("period_end", OffsetDateTime.class)),
                rs.getString("currency"),
                rs.getLong("base_amount_paise"),
                rs.getInt("tax_rate_bps"),
                rs.getLong("cgst_paise"),
                rs.getLong("sgst_paise"),
                rs.getLong("igst_paise"),
                rs.getLong("tax_paise"),
                rs.getLong("total_amount_paise"),
                rs.getString("supply_type"),
                rs.getString("seller_legal_name"),
                rs.getString("seller_gstin"),
                rs.getString("seller_state_code"),
                rs.getString("merchant_legal_name"),
                rs.getString("merchant_gstin"),
                rs.getString("place_of_supply"),
                rs.getString("sac_code"),
                rs.getBoolean("gst_provisional"),
                rs.getString("state"),
                rs.getString("snapshot_json"),
                rs.getString("object_key"),
                toInstant(rs.getObject("issued_at", OffsetDateTime.class)),
                toInstant(rs.getObject("paid_at", OffsetDateTime.class)),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toUtc(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
