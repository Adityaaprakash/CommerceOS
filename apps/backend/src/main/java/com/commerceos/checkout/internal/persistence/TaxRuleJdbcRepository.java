package com.commerceos.checkout.internal.persistence;

import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.domain.TaxRule;
import com.commerceos.checkout.domain.TaxRuleStatus;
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
 * JDBC repository for tenant-scoped {@code public.tax_rules} protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class TaxRuleJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public TaxRuleJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void acquireBucketAdvisoryLock(UUID tenantId, String bucketLockKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))")
                .param("lockKey", bucketLockKey)
                .query(Object.class)
                .optional();
    }

    public void insert(TaxRule rule) {
        tenantTxExecutor.bindCurrentTransactionToTenant(rule.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.tax_rules (
                            id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                            gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :taxClass, :hsnCode, :minUnitPricePaise, :maxUnitPricePaise,
                            :gstRateBps, :effectiveFrom, :effectiveTo, :status, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", rule.id())
                .param("tenantId", rule.tenantId())
                .param("taxClass", rule.taxClass().name())
                .param("hsnCode", rule.hsnCode())
                .param("minUnitPricePaise", rule.minUnitPricePaise())
                .param("maxUnitPricePaise", rule.maxUnitPricePaise())
                .param("gstRateBps", rule.gstRateBps())
                .param("effectiveFrom", toUtcOffset(rule.effectiveFrom()))
                .param("effectiveTo", toUtcOffset(rule.effectiveTo()))
                .param("status", rule.status().name())
                .param("version", rule.version())
                .param("createdAt", toUtcOffset(rule.createdAt()))
                .param("updatedAt", toUtcOffset(rule.updatedAt()))
                .update();
    }

    public Optional<TaxRule> findById(UUID tenantId, UUID ruleId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                               gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                        FROM public.tax_rules
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", ruleId)
                .query(TaxRuleJdbcRepository::mapTaxRule)
                .optional();
    }

    public Optional<TaxRule> lockById(UUID tenantId, UUID ruleId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                               gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                        FROM public.tax_rules
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", ruleId)
                .query(TaxRuleJdbcRepository::mapTaxRule)
                .optional();
    }

    public List<TaxRule> lockActiveInBucketForUpdate(UUID tenantId, ProductTaxClass taxClass, String hsnCode) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (hsnCode == null) {
            return jdbcClient
                    .sql("""
                            SELECT id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                                   gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                            FROM public.tax_rules
                            WHERE tenant_id = :tenantId
                              AND status = 'ACTIVE'
                              AND tax_class = :taxClass
                              AND hsn_code IS NULL
                            ORDER BY id ASC
                            FOR UPDATE
                            """)
                    .param("tenantId", tenantId)
                    .param("taxClass", taxClass.name())
                    .query(TaxRuleJdbcRepository::mapTaxRule)
                    .list();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                               gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                        FROM public.tax_rules
                        WHERE tenant_id = :tenantId
                          AND status = 'ACTIVE'
                          AND tax_class = :taxClass
                          AND hsn_code = :hsnCode
                        ORDER BY id ASC
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("taxClass", taxClass.name())
                .param("hsnCode", hsnCode)
                .query(TaxRuleJdbcRepository::mapTaxRule)
                .list();
    }

    public int updateWithVersion(TaxRule updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.tax_rules
                        SET tax_class = :taxClass,
                            hsn_code = :hsnCode,
                            min_unit_price_paise = :minUnitPricePaise,
                            max_unit_price_paise = :maxUnitPricePaise,
                            gst_rate_bps = :gstRateBps,
                            effective_from = :effectiveFrom,
                            effective_to = :effectiveTo,
                            status = :status,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("taxClass", updated.taxClass().name())
                .param("hsnCode", updated.hsnCode())
                .param("minUnitPricePaise", updated.minUnitPricePaise())
                .param("maxUnitPricePaise", updated.maxUnitPricePaise())
                .param("gstRateBps", updated.gstRateBps())
                .param("effectiveFrom", toUtcOffset(updated.effectiveFrom()))
                .param("effectiveTo", toUtcOffset(updated.effectiveTo()))
                .param("status", updated.status().name())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public List<TaxRule> findActiveEffectiveRules(UUID tenantId, Instant asOf) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                               gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                        FROM public.tax_rules
                        WHERE tenant_id = :tenantId
                          AND status = 'ACTIVE'
                          AND effective_from <= :asOf
                          AND (effective_to IS NULL OR :asOf < effective_to)
                        ORDER BY length(COALESCE(hsn_code, '')) DESC, min_unit_price_paise ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("asOf", toUtcOffset(asOf))
                .query(TaxRuleJdbcRepository::mapTaxRule)
                .list();
    }

    public List<TaxRule> listKeyset(
            UUID tenantId,
            ProductTaxClass taxClassFilter,
            TaxRuleStatus statusFilter,
            String hsnCodeFilter,
            Instant cursorCreatedAt,
            UUID cursorId,
            int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                       gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                FROM public.tax_rules
                WHERE tenant_id = :tenantId
                """);
        if (taxClassFilter != null) {
            sql.append(" AND tax_class = :taxClass");
        }
        if (statusFilter != null) {
            sql.append(" AND status = :status");
        }
        if (hsnCodeFilter != null) {
            sql.append(" AND hsn_code = :hsnCode");
        }
        if (cursorCreatedAt != null && cursorId != null) {
            sql.append(" AND (created_at < :cursorCreatedAt OR (created_at = :cursorCreatedAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (taxClassFilter != null) {
            spec = spec.param("taxClass", taxClassFilter.name());
        }
        if (statusFilter != null) {
            spec = spec.param("status", statusFilter.name());
        }
        if (hsnCodeFilter != null) {
            spec = spec.param("hsnCode", hsnCodeFilter);
        }
        if (cursorCreatedAt != null && cursorId != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursorCreatedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne)
                .query(TaxRuleJdbcRepository::mapTaxRule)
                .list();
    }

    private static TaxRule mapTaxRule(ResultSet rs, int rowNum) throws SQLException {
        long maxRaw = rs.getLong("max_unit_price_paise");
        Long maxPrice = rs.wasNull() ? null : maxRaw;
        OffsetDateTime effTo = rs.getObject("effective_to", OffsetDateTime.class);
        return new TaxRule(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                ProductTaxClass.valueOf(rs.getString("tax_class")),
                rs.getString("hsn_code"),
                rs.getLong("min_unit_price_paise"),
                maxPrice,
                rs.getInt("gst_rate_bps"),
                rs.getObject("effective_from", OffsetDateTime.class).toInstant(),
                effTo == null ? null : effTo.toInstant(),
                TaxRuleStatus.valueOf(rs.getString("status")),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
