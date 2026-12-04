package com.commerceos.checkout.internal.persistence;

import com.commerceos.checkout.domain.Coupon;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponInputPolicy.NormalizedRuleInput;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.domain.PromotionRule;
import com.commerceos.checkout.domain.PromotionRuleType;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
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
 * JDBC repository for tenant-scoped {@code public.coupons} and {@code public.promotion_rules}
 * protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class CouponJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CouponJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insertCoupon(Coupon coupon) {
        tenantTxExecutor.bindCurrentTransactionToTenant(coupon.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.coupons (
                            id, tenant_id, normalized_code, name, description, discount_type,
                            discount_amount_paise, discount_rate_bps, max_discount_paise, min_subtotal_paise,
                            currency, valid_from, valid_until, usage_cap, per_customer_cap,
                            applies_to_all, verified_customer_required, status, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :code, :name, :description, :discountType,
                            :amountPaise, :rateBps, :maxDiscountPaise, :minSubtotalPaise,
                            :currency, :validFrom, :validUntil, :usageCap, :perCustomerCap,
                            :appliesToAll, :verifiedCustomerRequired, :status, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", coupon.id())
                .param("tenantId", coupon.tenantId())
                .param("code", coupon.normalizedCode())
                .param("name", coupon.name())
                .param("description", coupon.description())
                .param("discountType", coupon.discountType().name())
                .param("amountPaise", coupon.discountAmountPaise())
                .param("rateBps", coupon.discountRateBps())
                .param("maxDiscountPaise", coupon.maxDiscountPaise())
                .param("minSubtotalPaise", coupon.minSubtotalPaise())
                .param("currency", coupon.currency())
                .param("validFrom", toUtcOffset(coupon.validFrom()))
                .param("validUntil", toUtcOffset(coupon.validUntil()))
                .param("usageCap", coupon.usageCap())
                .param("perCustomerCap", coupon.perCustomerCap())
                .param("appliesToAll", coupon.appliesToAll())
                .param("verifiedCustomerRequired", coupon.verifiedCustomerRequired())
                .param("status", coupon.status().name())
                .param("version", coupon.version())
                .param("createdAt", toUtcOffset(coupon.createdAt()))
                .param("updatedAt", toUtcOffset(coupon.updatedAt()))
                .update();
    }

    public int updateCouponWithVersion(Coupon updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.coupons
                        SET normalized_code = :code,
                            name = :name,
                            description = :description,
                            discount_type = :discountType,
                            discount_amount_paise = :amountPaise,
                            discount_rate_bps = :rateBps,
                            max_discount_paise = :maxDiscountPaise,
                            min_subtotal_paise = :minSubtotalPaise,
                            valid_from = :validFrom,
                            valid_until = :validUntil,
                            usage_cap = :usageCap,
                            per_customer_cap = :perCustomerCap,
                            applies_to_all = :appliesToAll,
                            verified_customer_required = :verifiedCustomerRequired,
                            status = :status,
                            version = :newVersion,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("code", updated.normalizedCode())
                .param("name", updated.name())
                .param("description", updated.description())
                .param("discountType", updated.discountType().name())
                .param("amountPaise", updated.discountAmountPaise())
                .param("rateBps", updated.discountRateBps())
                .param("maxDiscountPaise", updated.maxDiscountPaise())
                .param("minSubtotalPaise", updated.minSubtotalPaise())
                .param("validFrom", toUtcOffset(updated.validFrom()))
                .param("validUntil", toUtcOffset(updated.validUntil()))
                .param("usageCap", updated.usageCap())
                .param("perCustomerCap", updated.perCustomerCap())
                .param("appliesToAll", updated.appliesToAll())
                .param("verifiedCustomerRequired", updated.verifiedCustomerRequired())
                .param("status", updated.status().name())
                .param("newVersion", updated.version())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public Optional<Coupon> findById(UUID tenantId, UUID couponId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseCouponSelect() + " WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", couponId)
                .query(this::mapCoupon)
                .optional();
    }

    public Optional<Coupon> lockById(UUID tenantId, UUID couponId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseCouponSelect() + " WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", couponId)
                .query(this::mapCoupon)
                .optional();
    }

    public Optional<Coupon> findActiveOrDraftByNormalizedCode(UUID tenantId, String normalizedCode) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseCouponSelect()
                        + " WHERE tenant_id = :tenantId AND normalized_code = :code AND status IN ('DRAFT', 'ACTIVE')"
                        + " ORDER BY status = 'ACTIVE' DESC LIMIT 1")
                .param("tenantId", tenantId)
                .param("code", normalizedCode)
                .query(this::mapCoupon)
                .optional();
    }

    public Optional<Coupon> findActiveByNormalizedCode(UUID tenantId, String normalizedCode) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseCouponSelect()
                        + " WHERE tenant_id = :tenantId AND normalized_code = :code AND status = 'ACTIVE'")
                .param("tenantId", tenantId)
                .param("code", normalizedCode)
                .query(this::mapCoupon)
                .optional();
    }

    public Optional<Coupon> lockActiveByNormalizedCode(UUID tenantId, String normalizedCode) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseCouponSelect()
                        + " WHERE tenant_id = :tenantId AND normalized_code = :code AND status = 'ACTIVE' FOR UPDATE")
                .param("tenantId", tenantId)
                .param("code", normalizedCode)
                .query(this::mapCoupon)
                .optional();
    }

    public List<Coupon> listKeyset(
            UUID tenantId,
            CouponStatus statusFilter,
            CouponDiscountType typeFilter,
            String codeQuery,
            DecodedCursor cursor,
            int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder(baseCouponSelect()).append(" WHERE tenant_id = :tenantId");
        if (statusFilter != null) {
            sql.append(" AND status = :status");
        }
        if (typeFilter != null) {
            sql.append(" AND discount_type = :discountType");
        }
        if (codeQuery != null) {
            sql.append(" AND normalized_code LIKE :codePrefix ESCAPE '\\'");
        }
        if (cursor != null) {
            sql.append(" AND (created_at < :cursorCreatedAt OR (created_at = :cursorCreatedAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (statusFilter != null) {
            spec = spec.param("status", statusFilter.name());
        }
        if (typeFilter != null) {
            spec = spec.param("discountType", typeFilter.name());
        }
        if (codeQuery != null) {
            spec = spec.param("codePrefix", escapeLikePrefix(codeQuery) + "%");
        }
        if (cursor != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursor.timestamp()))
                    .param("cursorId", cursor.id());
        }
        return spec.param("limit", limitPlusOne).query(this::mapCoupon).list();
    }

    public void replaceRules(UUID tenantId, UUID couponId, List<NormalizedRuleInput> rules, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("DELETE FROM public.promotion_rules WHERE tenant_id = :tenantId AND coupon_id = :couponId")
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .update();
        if (rules == null || rules.isEmpty()) {
            return;
        }
        OffsetDateTime ts = toUtcOffset(now);
        for (NormalizedRuleInput rule : rules) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.promotion_rules (
                                id, tenant_id, coupon_id, rule_type, product_id, collection_id, created_at, updated_at
                            ) VALUES (
                                :id, :tenantId, :couponId, :ruleType, :productId, :collectionId, :now, :now
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tenantId", tenantId)
                    .param("couponId", couponId)
                    .param("ruleType", rule.ruleType().name())
                    .param("productId", rule.productId())
                    .param("collectionId", rule.collectionId())
                    .param("now", ts)
                    .update();
        }
    }

    public List<PromotionRule> findRulesByCouponId(UUID tenantId, UUID couponId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, coupon_id, rule_type, product_id, collection_id, created_at, updated_at
                        FROM public.promotion_rules
                        WHERE tenant_id = :tenantId AND coupon_id = :couponId
                        ORDER BY rule_type ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("couponId", couponId)
                .query(this::mapRule)
                .list();
    }

    public Map<UUID, List<PromotionRule>> findRulesByCouponIds(UUID tenantId, List<UUID> couponIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (couponIds == null || couponIds.isEmpty()) {
            return Map.of();
        }
        List<PromotionRule> rows = jdbcClient
                .sql("""
                        SELECT id, tenant_id, coupon_id, rule_type, product_id, collection_id, created_at, updated_at
                        FROM public.promotion_rules
                        WHERE tenant_id = :tenantId AND coupon_id IN (:couponIds)
                        ORDER BY rule_type ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("couponIds", couponIds)
                .query(this::mapRule)
                .list();
        Map<UUID, List<PromotionRule>> grouped = new LinkedHashMap<>();
        for (PromotionRule rule : rows) {
            grouped.computeIfAbsent(rule.couponId(), k -> new java.util.ArrayList<>())
                    .add(rule);
        }
        return grouped;
    }

    private static String escapeLikePrefix(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String baseCouponSelect() {
        return """
                SELECT id, tenant_id, normalized_code, name, description, discount_type,
                       discount_amount_paise, discount_rate_bps, max_discount_paise, min_subtotal_paise,
                       currency, valid_from, valid_until, usage_cap, per_customer_cap,
                       applies_to_all, verified_customer_required, status, version, created_at, updated_at
                FROM public.coupons
                """;
    }

    private Coupon mapCoupon(ResultSet rs, int rowNum) throws SQLException {
        OffsetDateTime validUntil = rs.getObject("valid_until", OffsetDateTime.class);
        Long amountPaise = rs.getObject("discount_amount_paise", Long.class);
        Integer rateBps = rs.getObject("discount_rate_bps", Integer.class);
        Long maxDiscPaise = rs.getObject("max_discount_paise", Long.class);
        Long minSubPaise = rs.getObject("min_subtotal_paise", Long.class);
        Integer usageCap = rs.getObject("usage_cap", Integer.class);
        Integer perCustCap = rs.getObject("per_customer_cap", Integer.class);
        return new Coupon(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("normalized_code"),
                rs.getString("name"),
                rs.getString("description"),
                CouponDiscountType.valueOf(rs.getString("discount_type")),
                amountPaise,
                rateBps,
                maxDiscPaise,
                minSubPaise,
                rs.getString("currency"),
                rs.getObject("valid_from", OffsetDateTime.class).toInstant(),
                validUntil == null ? null : validUntil.toInstant(),
                usageCap,
                perCustCap,
                rs.getBoolean("applies_to_all"),
                rs.getBoolean("verified_customer_required"),
                CouponStatus.valueOf(rs.getString("status")),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private PromotionRule mapRule(ResultSet rs, int rowNum) throws SQLException {
        return new PromotionRule(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("coupon_id", UUID.class),
                PromotionRuleType.valueOf(rs.getString("rule_type")),
                rs.getObject("product_id", UUID.class),
                rs.getObject("collection_id", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
