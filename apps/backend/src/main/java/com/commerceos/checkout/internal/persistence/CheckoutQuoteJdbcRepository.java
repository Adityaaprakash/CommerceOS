package com.commerceos.checkout.internal.persistence;

import com.commerceos.checkout.domain.CheckoutQuote;
import com.commerceos.checkout.domain.CheckoutQuoteStatus;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Parameterized JDBC repository for {@code public.checkout_quotes} protected by PostgreSQL
 * {@code FORCE ROW LEVEL SECURITY} and tenant-scoped composite foreign keys.
 */
@Repository
public class CheckoutQuoteJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, cart_id, cart_version, customer_id, guest_cart_token_hash,
            coupon_id, shipping_zone_id, currency, components::text AS components_json,
            cod_fee_paise, grand_total_paise, address_snapshot::text AS address_snapshot_json,
            policy_version, expires_at, quote_hash, status, created_at, invalidated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CheckoutQuoteJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public Instant dbClockNow(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT clock_timestamp()")
                .query((rs, rowNum) -> rs.getObject(1, OffsetDateTime.class).toInstant())
                .single();
    }

    public void insert(CheckoutQuote quote) {
        Objects.requireNonNull(quote, "quote must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(quote.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.checkout_quotes (
                            id, tenant_id, cart_id, cart_version, customer_id, guest_cart_token_hash,
                            coupon_id, shipping_zone_id, currency, components, cod_fee_paise,
                            grand_total_paise, address_snapshot, policy_version, expires_at,
                            quote_hash, status, created_at, invalidated_at
                        ) VALUES (
                            :id, :tenantId, :cartId, :cartVersion, :customerId, :guestCartTokenHash,
                            :couponId, :shippingZoneId, :currency, cast(:components as jsonb), :codFeePaise,
                            :grandTotalPaise, cast(:addressSnapshot as jsonb), :policyVersion, :expiresAt,
                            :quoteHash, :status, :createdAt, :invalidatedAt
                        )
                        """)
                .param("id", quote.id())
                .param("tenantId", quote.tenantId())
                .param("cartId", quote.cartId())
                .param("cartVersion", quote.cartVersion())
                .param("customerId", quote.customerId())
                .param("guestCartTokenHash", quote.guestCartTokenHash())
                .param("couponId", quote.couponId())
                .param("shippingZoneId", quote.shippingZoneId())
                .param("currency", quote.currency())
                .param("components", quote.componentsJson())
                .param("codFeePaise", quote.codFeePaise())
                .param("grandTotalPaise", quote.grandTotalPaise())
                .param("addressSnapshot", quote.addressSnapshotJson())
                .param("policyVersion", quote.policyVersion())
                .param("expiresAt", utc(quote.expiresAt()))
                .param("quoteHash", quote.quoteHash())
                .param("status", quote.status().name())
                .param("createdAt", utc(quote.createdAt()))
                .param("invalidatedAt", quote.invalidatedAt() == null ? null : utc(quote.invalidatedAt()))
                .update();
    }

    public Optional<CheckoutQuote> findById(UUID tenantId, UUID quoteId) {
        return queryById(tenantId, quoteId, "");
    }

    public Optional<CheckoutQuote> lockByIdForShare(UUID tenantId, UUID quoteId) {
        return queryById(tenantId, quoteId, " FOR SHARE");
    }

    private Optional<CheckoutQuote> queryById(UUID tenantId, UUID quoteId, String lockClause) {
        Objects.requireNonNull(quoteId, "quoteId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.checkout_quotes WHERE tenant_id = :tenantId AND id = :id"
                        + lockClause)
                .param("tenantId", tenantId)
                .param("id", quoteId)
                .query(this::mapRow)
                .optional();
    }

    private CheckoutQuote mapRow(ResultSet rs, int rowNum) throws SQLException {
        OffsetDateTime invalidated = rs.getObject("invalidated_at", OffsetDateTime.class);
        return new CheckoutQuote(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("cart_id", UUID.class),
                rs.getLong("cart_version"),
                rs.getObject("customer_id", UUID.class),
                rs.getString("guest_cart_token_hash"),
                rs.getObject("coupon_id", UUID.class),
                rs.getObject("shipping_zone_id", UUID.class),
                rs.getString("currency"),
                rs.getString("components_json"),
                rs.getLong("cod_fee_paise"),
                rs.getLong("grand_total_paise"),
                rs.getString("address_snapshot_json"),
                rs.getLong("policy_version"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getString("quote_hash"),
                CheckoutQuoteStatus.valueOf(rs.getString("status")),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                invalidated == null ? null : invalidated.toInstant());
    }

    private static OffsetDateTime utc(Instant value) {
        return OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
    }
}
