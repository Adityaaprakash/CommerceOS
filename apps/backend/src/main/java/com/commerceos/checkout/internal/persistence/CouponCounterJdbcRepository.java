package com.commerceos.checkout.internal.persistence;

import com.commerceos.checkout.domain.CouponCounter;
import com.commerceos.checkout.domain.CouponCounter.CounterScope;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC repository for authoritative row-locked {@code public.coupon_counters} protected by
 * PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class CouponCounterJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CouponCounterJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public Instant fetchDatabaseClockTimestamp() {
        return jdbcClient
                .sql("SELECT clock_timestamp()")
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }

    public void ensureGlobalCounterExists(UUID tenantId, UUID couponId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime ts = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        jdbcClient
                .sql("""
                        INSERT INTO public.coupon_counters (
                            id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                            reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :couponId, 'GLOBAL', NULL,
                            0, 0, 0, 1, :now, :now
                        )
                        ON CONFLICT (tenant_id, coupon_id) WHERE counter_scope = 'GLOBAL'
                        DO NOTHING
                        """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .param("now", ts)
                .update();
    }

    public void ensureCustomerCounterExists(UUID tenantId, UUID couponId, String verifiedCustomerKey, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime ts = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        jdbcClient
                .sql("""
                        INSERT INTO public.coupon_counters (
                            id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                            reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :couponId, 'CUSTOMER', :custKey,
                            0, 0, 0, 1, :now, :now
                        )
                        ON CONFLICT (tenant_id, coupon_id, verified_customer_key) WHERE counter_scope = 'CUSTOMER'
                        DO NOTHING
                        """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .param("custKey", verifiedCustomerKey)
                .param("now", ts)
                .update();
    }

    public Optional<CouponCounter> lockGlobalCounter(UUID tenantId, UUID couponId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                               reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                        FROM public.coupon_counters
                        WHERE tenant_id = :tenantId AND coupon_id = :couponId AND counter_scope = 'GLOBAL'
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .query(this::mapCounter)
                .optional();
    }

    public Optional<CouponCounter> lockCustomerCounter(UUID tenantId, UUID couponId, String verifiedCustomerKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                               reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                        FROM public.coupon_counters
                        WHERE tenant_id = :tenantId
                          AND coupon_id = :couponId
                          AND counter_scope = 'CUSTOMER'
                          AND verified_customer_key = :custKey
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .param("custKey", verifiedCustomerKey)
                .query(this::mapCounter)
                .optional();
    }

    public Optional<CouponCounter> findCustomerCounter(UUID tenantId, UUID couponId, String verifiedCustomerKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                               reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                        FROM public.coupon_counters
                        WHERE tenant_id = :tenantId
                          AND coupon_id = :couponId
                          AND counter_scope = 'CUSTOMER'
                          AND verified_customer_key = :custKey
                        """)
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .param("custKey", verifiedCustomerKey)
                .query(this::mapCounter)
                .optional();
    }

    public Optional<CouponCounter> findGlobalCounter(UUID tenantId, UUID couponId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                               reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                        FROM public.coupon_counters
                        WHERE tenant_id = :tenantId AND coupon_id = :couponId AND counter_scope = 'GLOBAL'
                        """)
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .query(this::mapCounter)
                .optional();
    }

    public Map<UUID, CouponCounter> findGlobalCountersByCouponIds(UUID tenantId, List<UUID> couponIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (couponIds == null || couponIds.isEmpty()) {
            return Map.of();
        }
        List<CouponCounter> rows = jdbcClient
                .sql("""
                        SELECT id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                               reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                        FROM public.coupon_counters
                        WHERE tenant_id = :tenantId AND coupon_id IN (:couponIds) AND counter_scope = 'GLOBAL'
                        """)
                .param("tenantId", tenantId)
                .param("couponIds", couponIds)
                .query(this::mapCounter)
                .list();
        Map<UUID, CouponCounter> byId = new LinkedHashMap<>(rows.size());
        for (CouponCounter counter : rows) {
            byId.put(counter.couponId(), counter);
        }
        return byId;
    }

    public List<CouponCounter> findCustomerCountersByCouponId(UUID tenantId, UUID couponId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                               reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                        FROM public.coupon_counters
                        WHERE tenant_id = :tenantId AND coupon_id = :couponId AND counter_scope = 'CUSTOMER'
                        ORDER BY verified_customer_key ASC
                        """)
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .query(this::mapCounter)
                .list();
    }

    public int findMaxCustomerCommittedUsage(UUID tenantId, UUID couponId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer maxVal = jdbcClient
                .sql("""
                        SELECT COALESCE(MAX(reserved_count + redeemed_count), 0)::int
                        FROM public.coupon_counters
                        WHERE tenant_id = :tenantId AND coupon_id = :couponId AND counter_scope = 'CUSTOMER'
                        """)
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .query(Integer.class)
                .single();
        return maxVal == null ? 0 : maxVal;
    }

    public int incrementReserved(UUID tenantId, UUID counterId, Integer usageCap, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                UPDATE public.coupon_counters
                SET reserved_count = reserved_count + 1,
                    version = version + 1,
                    updated_at = :now
                WHERE tenant_id = :tenantId
                  AND id = :counterId
                """);
        if (usageCap != null) {
            sql.append(" AND (reserved_count + redeemed_count) < :usageCap");
        }
        JdbcClient.StatementSpec spec = jdbcClient
                .sql(sql.toString())
                .param("tenantId", tenantId)
                .param("counterId", counterId)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        if (usageCap != null) {
            spec = spec.param("usageCap", usageCap);
        }
        return spec.update();
    }

    public int transitionReservedToRedeemed(UUID tenantId, UUID counterId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_counters
                        SET reserved_count = reserved_count - 1,
                            redeemed_count = redeemed_count + 1,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :counterId
                          AND reserved_count >= 1
                        """)
                .param("tenantId", tenantId)
                .param("counterId", counterId)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .update();
    }

    public int incrementRedeemedDirect(UUID tenantId, UUID counterId, Integer usageCap, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String capPredicate = usageCap == null ? "" : " AND (reserved_count + redeemed_count) < :usageCap";
        JdbcClient.StatementSpec spec = jdbcClient
                .sql("""
                        UPDATE public.coupon_counters
                        SET redeemed_count = redeemed_count + 1,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :counterId
                        """ + capPredicate)
                .param("tenantId", tenantId)
                .param("counterId", counterId)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        if (usageCap != null) {
            spec = spec.param("usageCap", usageCap);
        }
        return spec.update();
    }

    public int incrementOverageRedeemedCount(UUID tenantId, UUID counterId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_counters
                        SET overage_redeemed_count = overage_redeemed_count + 1,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :counterId
                        """)
                .param("tenantId", tenantId)
                .param("counterId", counterId)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .update();
    }

    public int decrementReserved(UUID tenantId, UUID counterId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_counters
                        SET reserved_count = reserved_count - 1,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :counterId
                          AND reserved_count >= 1
                        """)
                .param("tenantId", tenantId)
                .param("counterId", counterId)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .update();
    }

    public int anonymizeCustomerKey(UUID tenantId, String originalKey, String erasedPseudonymKey, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_counters
                        SET verified_customer_key = :erasedKey,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND counter_scope = 'CUSTOMER'
                          AND verified_customer_key = :originalKey
                        """)
                .param("tenantId", tenantId)
                .param("originalKey", originalKey)
                .param("erasedKey", erasedPseudonymKey)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .update();
    }

    private CouponCounter mapCounter(ResultSet rs, int rowNum) throws SQLException {
        return new CouponCounter(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("coupon_id", UUID.class),
                CounterScope.valueOf(rs.getString("counter_scope")),
                rs.getString("verified_customer_key"),
                rs.getInt("reserved_count"),
                rs.getInt("redeemed_count"),
                rs.getInt("overage_redeemed_count"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
