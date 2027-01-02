package com.commerceos.platformops.internal.entitlement;

import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class UsageCounterJdbcRepository {

    private final TenantTransactionExecutor tenantTxExecutor;
    private final JdbcClient jdbcClient;

    public UsageCounterJdbcRepository(TenantTransactionExecutor tenantTxExecutor, JdbcClient jdbcClient) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public long ensureAndLockCounter(UUID tenantId, String entitlementKey, String period, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(entitlementKey, "entitlementKey must not be null");
        Objects.requireNonNull(period, "period must not be null");
        Objects.requireNonNull(now, "now must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        jdbcClient
                .sql("""
                        INSERT INTO public.usage_counters (
                            tenant_id, entitlement_key, period, used_value, updated_at
                        ) VALUES (
                            :tenantId, :key, :period, 0, :now
                        )
                        ON CONFLICT (tenant_id, entitlement_key, period) DO NOTHING
                        """)
                .param("tenantId", tenantId)
                .param("key", entitlementKey)
                .param("period", period)
                .param("now", utcNow)
                .update();

        return jdbcClient
                .sql("""
                        SELECT used_value
                        FROM public.usage_counters
                        WHERE tenant_id = :tenantId
                          AND entitlement_key = :key
                          AND period = :period
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("key", entitlementKey)
                .param("period", period)
                .query(Long.class)
                .single();
    }

    public void updateCounter(UUID tenantId, String entitlementKey, String period, long usedValue, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(entitlementKey, "entitlementKey must not be null");
        Objects.requireNonNull(period, "period must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (usedValue < 0) {
            throw new IllegalArgumentException("usedValue must be non-negative");
        }
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        jdbcClient
                .sql("""
                        UPDATE public.usage_counters
                        SET used_value = :usedValue,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND entitlement_key = :key
                          AND period = :period
                        """)
                .param("tenantId", tenantId)
                .param("key", entitlementKey)
                .param("period", period)
                .param("usedValue", usedValue)
                .param("now", utcNow)
                .update();
    }

    public OptionalLong findCurrentUsed(UUID tenantId, String entitlementKey, String period) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(entitlementKey, "entitlementKey must not be null");
        Objects.requireNonNull(period, "period must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        List<Long> values = jdbcClient
                .sql("""
                        SELECT used_value
                        FROM public.usage_counters
                        WHERE tenant_id = :tenantId
                          AND entitlement_key = :key
                          AND period = :period
                        """)
                .param("tenantId", tenantId)
                .param("key", entitlementKey)
                .param("period", period)
                .query(Long.class)
                .list();
        return values.isEmpty() ? OptionalLong.empty() : OptionalLong.of(values.getFirst());
    }

    public String findTenantTimezone(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        List<String> zones = jdbcClient
                .sql("SELECT timezone FROM public.tenants WHERE id = :tenantId")
                .param("tenantId", tenantId)
                .query(String.class)
                .list();
        return zones.isEmpty() || zones.getFirst() == null || zones.getFirst().isBlank()
                ? "Asia/Kolkata"
                : zones.getFirst();
    }

    public Optional<TenantPolicySnapshot> findTenantPolicySnapshot(UUID tenantId, String featureCode) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(featureCode, "featureCode must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT t.status AS tenant_status,
                               t.timezone AS tenant_timezone,
                               s.state AS subscription_state,
                               p.code AS plan_code,
                               e.enabled AS feature_enabled,
                               e.limit_value AS feature_limit_value
                        FROM public.tenants t
                        LEFT JOIN LATERAL (
                            SELECT sub.plan_id, sub.state
                            FROM public.subscriptions sub
                            WHERE sub.tenant_id = t.id
                            ORDER BY CASE
                                         WHEN sub.state IN ('ACTIVE', 'TRIALING', 'PAST_DUE') THEN 0
                                         ELSE 1
                                     END ASC,
                                     sub.updated_at DESC,
                                     sub.created_at DESC,
                                     sub.id DESC
                            LIMIT 1
                        ) s ON true
                        LEFT JOIN public.plans p
                            ON p.id = s.plan_id
                        LEFT JOIN public.entitlements e
                            ON e.plan_id = s.plan_id AND e.feature_code = :featureCode
                        WHERE t.id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .param("featureCode", featureCode)
                .query(UsageCounterJdbcRepository::mapPolicySnapshot)
                .optional();
    }

    public long computeAuthoritativeCount(UUID tenantId, QuotaResource resource, String period, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(resource, "resource must not be null");
        Objects.requireNonNull(period, "period must not be null");
        Objects.requireNonNull(now, "now must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        return switch (resource) {
            case PRODUCTS ->
                jdbcClient
                        .sql("""
                            SELECT COUNT(*)
                            FROM public.products
                            WHERE tenant_id = :tenantId AND status <> 'ARCHIVED'
                            """)
                        .param("tenantId", tenantId)
                        .query(Long.class)
                        .single();
            case SKUS ->
                jdbcClient
                        .sql("""
                            SELECT COUNT(*)
                            FROM public.product_variants pv
                            INNER JOIN public.products p
                                ON p.tenant_id = pv.tenant_id AND p.id = pv.product_id
                            WHERE pv.tenant_id = :tenantId
                              AND pv.active = true
                              AND p.status <> 'ARCHIVED'
                            """)
                        .param("tenantId", tenantId)
                        .query(Long.class)
                        .single();
            case ADDONS ->
                jdbcClient
                        .sql("""
                            SELECT COUNT(*)
                            FROM public.addon_definitions
                            WHERE tenant_id = :tenantId AND active = true
                            """)
                        .param("tenantId", tenantId)
                        .query(Long.class)
                        .single();
            case COUPONS ->
                jdbcClient
                        .sql("""
                            SELECT COUNT(*)
                            FROM public.coupons
                            WHERE tenant_id = :tenantId AND status = 'ACTIVE'
                            """)
                        .param("tenantId", tenantId)
                        .query(Long.class)
                        .single();
            case STAFF_SEATS ->
                jdbcClient
                        .sql("""
                            SELECT COALESCE(
                                (SELECT COUNT(*)
                                 FROM public.memberships m
                                 WHERE m.tenant_id = :tenantId AND m.status = 'ACTIVE'),
                                0
                            ) + COALESCE(
                                (SELECT COUNT(*)
                                 FROM public.staff_invitations si
                                 WHERE si.tenant_id = :tenantId AND si.status = 'PENDING' AND si.expires_at > :now),
                                0
                            )
                            """)
                        .param("tenantId", tenantId)
                        .param("now", utcNow)
                        .query(Long.class)
                        .single();
            case CUSTOM_DOMAINS ->
                jdbcClient
                        .sql("""
                            SELECT COUNT(*)
                            FROM public.tenant_domains
                            WHERE tenant_id = :tenantId
                              AND domain_type = 'CUSTOM'
                              AND status <> 'DISCONNECTED'
                            """)
                        .param("tenantId", tenantId)
                        .query(Long.class)
                        .single();
            case STORAGE_BYTES ->
                jdbcClient
                        .sql("""
                            SELECT COALESCE(SUM(COALESCE(verified_size_bytes, expected_size_bytes)), 0)
                            FROM public.product_images
                            WHERE tenant_id = :tenantId
                              AND active = true
                              AND (
                                  status IN ('QUARANTINED', 'SCANNING', 'PUBLISHED')
                                  OR (status = 'UPLOADING' AND upload_expires_at > :now)
                              )
                            """)
                        .param("tenantId", tenantId)
                        .param("now", utcNow)
                        .query(Long.class)
                        .single();
            case MONTHLY_ORDERS ->
                jdbcClient
                        .sql("""
                            SELECT COUNT(*)
                            FROM public.orders o
                            INNER JOIN public.tenants t ON t.id = o.tenant_id
                            WHERE o.tenant_id = :tenantId
                              AND o.is_test = false
                              AND to_char(o.created_at AT TIME ZONE t.timezone, 'YYYY-MM') = :period
                            """)
                        .param("tenantId", tenantId)
                        .param("period", period)
                        .query(Long.class)
                        .single();
        };
    }

    private static TenantPolicySnapshot mapPolicySnapshot(ResultSet rs, int rowNum) throws SQLException {
        long limitRaw = rs.getLong("feature_limit_value");
        Long limit = rs.wasNull() ? null : limitRaw;
        boolean enabledRaw = rs.getBoolean("feature_enabled");
        Boolean enabled = rs.wasNull() ? null : enabledRaw;
        return new TenantPolicySnapshot(
                TenantStatus.valueOf(rs.getString("tenant_status")),
                rs.getString("tenant_timezone"),
                rs.getString("subscription_state"),
                rs.getString("plan_code"),
                enabled,
                limit);
    }

    public record TenantPolicySnapshot(
            TenantStatus tenantStatus,
            String timezone,
            String subscriptionState,
            String planCode,
            Boolean featureEnabled,
            Long limitValue) {}
}
