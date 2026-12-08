package com.commerceos.checkout.internal.persistence;

import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponRedemption;
import com.commerceos.checkout.domain.CouponRedemptionState;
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
 * JDBC repository for tenant-scoped {@code public.coupon_redemptions} protected by
 * PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class CouponRedemptionJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CouponRedemptionJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record ExpiryCandidateRef(UUID redemptionId, UUID couponId, String verifiedCustomerKey) {}

    public record RedemptionCountSummary(
            int reservedCount, int redeemedCount, int overageRedeemedCount, int expiredOrReleasedCount) {}

    public void acquireOperationLock(UUID tenantId, String operationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))")
                .param("lockKey", "coupon-op:" + tenantId + ":" + operationKey)
                .query(Object.class)
                .optional();
    }

    public void insert(CouponRedemption r) {
        tenantTxExecutor.bindCurrentTransactionToTenant(r.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.coupon_redemptions (
                            id, tenant_id, coupon_id, customer_id, verified_customer_key, order_id,
                            operation_key, request_hash, coupon_code_snapshot, coupon_version_snapshot,
                            discount_type_snapshot, eligible_basis_paise, discount_amount_paise, currency,
                            state, overage_flag, release_reason, anonymized_at,
                            reserved_at, expires_at, redeemed_at, released_at, expired_at,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :couponId, :customerId, :custKey, :orderId,
                            :opKey, :reqHash, :codeSnap, :verSnap,
                            :typeSnap, :eligBasis, :discAmt, :currency,
                            :state, :overageFlag, :releaseReason, :anonAt,
                            :reservedAt, :expiresAt, :redeemedAt, :releasedAt, :expiredAt,
                            :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", r.id())
                .param("tenantId", r.tenantId())
                .param("couponId", r.couponId())
                .param("customerId", r.customerId())
                .param("custKey", r.verifiedCustomerKey())
                .param("orderId", r.orderId())
                .param("opKey", r.operationKey())
                .param("reqHash", r.requestHash())
                .param("codeSnap", r.couponCodeSnapshot())
                .param("verSnap", r.couponVersionSnapshot())
                .param("typeSnap", r.discountTypeSnapshot().name())
                .param("eligBasis", r.eligibleBasisPaise())
                .param("discAmt", r.discountAmountPaise())
                .param("currency", r.currency())
                .param("state", r.state().name())
                .param("overageFlag", r.overageFlag())
                .param("releaseReason", r.releaseReason())
                .param("anonAt", toUtcOffset(r.anonymizedAt()))
                .param("reservedAt", toUtcOffset(r.reservedAt()))
                .param("expiresAt", toUtcOffset(r.expiresAt()))
                .param("redeemedAt", toUtcOffset(r.redeemedAt()))
                .param("releasedAt", toUtcOffset(r.releasedAt()))
                .param("expiredAt", toUtcOffset(r.expiredAt()))
                .param("version", r.version())
                .param("createdAt", toUtcOffset(r.createdAt()))
                .param("updatedAt", toUtcOffset(r.updatedAt()))
                .update();
    }

    public Optional<CouponRedemption> findById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect() + " WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", id)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CouponRedemption> findByOperationKey(UUID tenantId, String operationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect() + " WHERE tenant_id = :tenantId AND operation_key = :opKey")
                .param("tenantId", tenantId)
                .param("opKey", operationKey)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CouponRedemption> lockById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect() + " WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", id)
                .query(this::mapRow)
                .optional();
    }

    public int transitionReservedToRedeemed(UUID tenantId, UUID id, UUID orderId, Instant redeemedAt, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_redemptions
                        SET state = 'REDEEMED',
                            order_id = COALESCE(order_id, :orderId),
                            redeemed_at = :redeemedAt,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state = 'RESERVED'
                          AND expires_at > clock_timestamp()
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .param("orderId", orderId)
                .param("redeemedAt", toUtcOffset(redeemedAt))
                .param("now", toUtcOffset(now))
                .update();
    }

    public int transitionReservedToRedeemedIgnoringExpiry(
            UUID tenantId, UUID id, UUID orderId, Instant redeemedAt, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_redemptions
                        SET state = 'REDEEMED',
                            order_id = COALESCE(order_id, :orderId),
                            redeemed_at = :redeemedAt,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state = 'RESERVED'
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .param("orderId", orderId)
                .param("redeemedAt", toUtcOffset(redeemedAt))
                .param("now", toUtcOffset(now))
                .update();
    }

    public int transitionExpiredToRedeemed(
            UUID tenantId, UUID id, UUID orderId, boolean overageFlag, Instant redeemedAt, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_redemptions
                        SET state = 'REDEEMED',
                            order_id = COALESCE(order_id, :orderId),
                            overage_flag = :overageFlag,
                            expired_at = NULL,
                            redeemed_at = :redeemedAt,
                            release_reason = CASE
                                WHEN :overageFlag THEN 'ADR-011 late-capture audited coupon overage'
                                ELSE release_reason
                            END,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state = 'EXPIRED'
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .param("orderId", orderId)
                .param("overageFlag", overageFlag)
                .param("redeemedAt", toUtcOffset(redeemedAt))
                .param("now", toUtcOffset(now))
                .update();
    }

    public int transitionReservedToReleased(UUID tenantId, UUID id, String reason, Instant releasedAt, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_redemptions
                        SET state = 'RELEASED',
                            release_reason = :reason,
                            released_at = :releasedAt,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state = 'RESERVED'
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .param("reason", reason)
                .param("releasedAt", toUtcOffset(releasedAt))
                .param("now", toUtcOffset(now))
                .update();
    }

    public List<UUID> findDueExpiredIds(UUID tenantId, int batchSize) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id
                        FROM public.coupon_redemptions
                        WHERE tenant_id = :tenantId
                          AND state = 'RESERVED'
                          AND expires_at <= clock_timestamp()
                        ORDER BY expires_at ASC, id ASC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("limit", batchSize)
                .query(UUID.class)
                .list();
    }

    public Optional<ExpiryCandidateRef> findDueRefForExpiryClaim(UUID tenantId, UUID redemptionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, coupon_id, verified_customer_key
                        FROM public.coupon_redemptions
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state = 'RESERVED'
                          AND expires_at <= clock_timestamp()
                        """)
                .param("tenantId", tenantId)
                .param("id", redemptionId)
                .query((rs, rowNum) -> new ExpiryCandidateRef(
                        rs.getObject("id", UUID.class),
                        rs.getObject("coupon_id", UUID.class),
                        rs.getString("verified_customer_key")))
                .optional();
    }

    public Optional<CouponRedemption> lockDueCandidateSkipLocked(UUID tenantId, UUID redemptionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect()
                        + " WHERE tenant_id = :tenantId AND id = :id AND state = 'RESERVED'"
                        + " AND expires_at <= clock_timestamp() FOR UPDATE SKIP LOCKED")
                .param("tenantId", tenantId)
                .param("id", redemptionId)
                .query(this::mapRow)
                .optional();
    }

    public int transitionReservedToExpired(UUID tenantId, UUID redemptionId, Instant expiredAt, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_redemptions
                        SET state = 'EXPIRED',
                            release_reason = COALESCE(release_reason, 'Reservation hold expired past expires_at'),
                            expired_at = :expiredAt,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state = 'RESERVED'
                        """)
                .param("tenantId", tenantId)
                .param("id", redemptionId)
                .param("expiredAt", toUtcOffset(expiredAt))
                .param("now", toUtcOffset(now))
                .update();
    }

    public long findOldestExpiredActiveLagSeconds(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long lag = jdbcClient
                .sql("""
                        SELECT COALESCE(
                            MAX(FLOOR(EXTRACT(EPOCH FROM (clock_timestamp() - expires_at))))::bigint,
                            0
                        )
                        FROM public.coupon_redemptions
                        WHERE tenant_id = :tenantId
                          AND state = 'RESERVED'
                          AND expires_at <= clock_timestamp()
                        """)
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();
        return lag == null || lag < 0L ? 0L : lag;
    }

    public List<UUID> findDistinctCouponIdsForCustomer(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT DISTINCT coupon_id
                        FROM public.coupon_redemptions
                        WHERE tenant_id = :tenantId AND customer_id = :customerId
                        ORDER BY coupon_id ASC
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(UUID.class)
                .list();
    }

    public List<CouponRedemption> lockActiveByCouponAndCustomer(UUID tenantId, UUID couponId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect()
                        + " WHERE tenant_id = :tenantId AND coupon_id = :couponId AND customer_id = :customerId"
                        + " AND state = 'RESERVED' ORDER BY id ASC FOR UPDATE")
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .param("customerId", customerId)
                .query(this::mapRow)
                .list();
    }

    public int anonymizeCustomerRedemptions(
            UUID tenantId,
            UUID customerId,
            String erasedPseudonymKey,
            String erasedRequestHashSeed,
            Instant anonymizedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.coupon_redemptions
                        SET customer_id = NULL,
                            verified_customer_key = CASE
                                WHEN verified_customer_key IS NULL THEN NULL
                                ELSE :erasedKey
                            END,
                            request_hash = encode(sha256(('erased|' || id::text || '|' || :erasedSeed)::bytea), 'hex'),
                            anonymized_at = COALESCE(anonymized_at, :now),
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId AND customer_id = :customerId
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("erasedKey", erasedPseudonymKey)
                .param("erasedSeed", erasedRequestHashSeed)
                .param("now", toUtcOffset(anonymizedAt))
                .update();
    }

    public java.util.Map<String, RedemptionCountSummary> summarizeDistinctCustomerKeysByCoupon(
            UUID tenantId, UUID couponId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        java.util.Map<String, RedemptionCountSummary> byKey = new java.util.LinkedHashMap<>();
        jdbcClient
                .sql("""
                        SELECT verified_customer_key,
                               COALESCE(SUM(CASE WHEN state = 'RESERVED' THEN 1 ELSE 0 END), 0)::int
                                   AS reserved_cnt,
                               COALESCE(SUM(CASE
                                   WHEN state = 'REDEEMED' AND overage_flag = false THEN 1 ELSE 0 END), 0)::int
                                   AS redeemed_cnt,
                               COALESCE(SUM(CASE
                                   WHEN state = 'REDEEMED' AND overage_flag = true THEN 1 ELSE 0 END), 0)::int
                                   AS overage_cnt,
                               COALESCE(SUM(CASE
                                   WHEN state IN ('RELEASED', 'EXPIRED') THEN 1 ELSE 0 END), 0)::int
                                   AS closed_cnt
                        FROM public.coupon_redemptions
                        WHERE tenant_id = :tenantId
                          AND coupon_id = :couponId
                          AND verified_customer_key IS NOT NULL
                        GROUP BY verified_customer_key
                        ORDER BY verified_customer_key ASC
                        """)
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .query((rs, rowNum) -> {
                    byKey.put(
                            rs.getString("verified_customer_key"),
                            new RedemptionCountSummary(
                                    rs.getInt("reserved_cnt"),
                                    rs.getInt("redeemed_cnt"),
                                    rs.getInt("overage_cnt"),
                                    rs.getInt("closed_cnt")));
                    return null;
                })
                .list();
        return byKey;
    }

    public List<CouponRedemption> listByCustomerId(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect()
                        + " WHERE tenant_id = :tenantId AND customer_id = :customerId"
                        + " ORDER BY created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapRow)
                .list();
    }

    public RedemptionCountSummary summarizeByCoupon(UUID tenantId, UUID couponId) {
        return querySummary(tenantId, couponId, null, """
                SELECT COALESCE(SUM(CASE WHEN state = 'RESERVED' THEN 1 ELSE 0 END), 0)::int
                           AS reserved_cnt,
                       COALESCE(SUM(CASE
                           WHEN state = 'REDEEMED' AND overage_flag = false THEN 1 ELSE 0 END), 0)::int
                           AS redeemed_cnt,
                       COALESCE(SUM(CASE
                           WHEN state = 'REDEEMED' AND overage_flag = true THEN 1 ELSE 0 END), 0)::int
                           AS overage_cnt,
                       COALESCE(SUM(CASE
                           WHEN state IN ('RELEASED', 'EXPIRED') THEN 1 ELSE 0 END), 0)::int
                           AS closed_cnt
                FROM public.coupon_redemptions
                WHERE tenant_id = :tenantId AND coupon_id = :couponId
                """);
    }

    public RedemptionCountSummary summarizeByCouponAndCustomerKey(
            UUID tenantId, UUID couponId, String verifiedCustomerKey) {
        return querySummary(tenantId, couponId, verifiedCustomerKey, """
                SELECT COALESCE(SUM(CASE WHEN state = 'RESERVED' THEN 1 ELSE 0 END), 0)::int
                           AS reserved_cnt,
                       COALESCE(SUM(CASE
                           WHEN state = 'REDEEMED' AND overage_flag = false THEN 1 ELSE 0 END), 0)::int
                           AS redeemed_cnt,
                       COALESCE(SUM(CASE
                           WHEN state = 'REDEEMED' AND overage_flag = true THEN 1 ELSE 0 END), 0)::int
                           AS overage_cnt,
                       COALESCE(SUM(CASE
                           WHEN state IN ('RELEASED', 'EXPIRED') THEN 1 ELSE 0 END), 0)::int
                           AS closed_cnt
                FROM public.coupon_redemptions
                WHERE tenant_id = :tenantId
                  AND coupon_id = :couponId
                  AND verified_customer_key = :custKey
                """);
    }

    private RedemptionCountSummary querySummary(UUID tenantId, UUID couponId, String verifiedCustomerKey, String sql) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        JdbcClient.StatementSpec spec =
                jdbcClient.sql(sql).param("tenantId", tenantId).param("couponId", couponId);
        if (verifiedCustomerKey != null) {
            spec = spec.param("custKey", verifiedCustomerKey);
        }
        return spec.query((rs, rowNum) -> new RedemptionCountSummary(
                        rs.getInt("reserved_cnt"),
                        rs.getInt("redeemed_cnt"),
                        rs.getInt("overage_cnt"),
                        rs.getInt("closed_cnt")))
                .single();
    }

    private static String baseSelect() {
        return """
                SELECT id, tenant_id, coupon_id, customer_id, verified_customer_key, order_id,
                       operation_key, request_hash, coupon_code_snapshot, coupon_version_snapshot,
                       discount_type_snapshot, eligible_basis_paise, discount_amount_paise, currency,
                       state, overage_flag, release_reason, anonymized_at,
                       reserved_at, expires_at, redeemed_at, released_at, expired_at,
                       version, created_at, updated_at
                FROM public.coupon_redemptions
                """;
    }

    private CouponRedemption mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new CouponRedemption(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("coupon_id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getString("verified_customer_key"),
                rs.getObject("order_id", UUID.class),
                rs.getString("operation_key"),
                rs.getString("request_hash"),
                rs.getString("coupon_code_snapshot"),
                rs.getLong("coupon_version_snapshot"),
                CouponDiscountType.valueOf(rs.getString("discount_type_snapshot")),
                rs.getLong("eligible_basis_paise"),
                rs.getLong("discount_amount_paise"),
                rs.getString("currency"),
                CouponRedemptionState.valueOf(rs.getString("state")),
                rs.getBoolean("overage_flag"),
                rs.getString("release_reason"),
                toInstant(rs.getObject("anonymized_at", OffsetDateTime.class)),
                rs.getObject("reserved_at", OffsetDateTime.class).toInstant(),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                toInstant(rs.getObject("redeemed_at", OffsetDateTime.class)),
                toInstant(rs.getObject("released_at", OffsetDateTime.class)),
                toInstant(rs.getObject("expired_at", OffsetDateTime.class)),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
