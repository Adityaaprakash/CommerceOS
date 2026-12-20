package com.commerceos.checkout.internal.persistence;

import com.commerceos.checkout.domain.Cart;
import com.commerceos.checkout.domain.CartItem;
import com.commerceos.checkout.domain.CartStatus;
import com.commerceos.checkout.domain.CartStoredSelection;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Parameterized JDBC repository for {@code public.carts} and {@code public.cart_items} protected
 * by PostgreSQL {@code FORCE ROW LEVEL SECURITY}.
 */
@Repository
public class CartJdbcRepository {

    private static final String CART_COLUMNS = """
            id, tenant_id, customer_id, guest_token_hash, status, applied_coupon_code,
            merged_into_cart_id, merged_at, anonymized_at, expires_at, version, created_at, updated_at
            """;

    private static final String ITEM_COLUMNS = """
            id, tenant_id, cart_id, product_id, variant_id, configuration::text AS configuration_json,
            configuration_hash, quantity, version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public CartJdbcRepository(
            JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor, JsonMapper jsonMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public Instant dbClockNow(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT clock_timestamp()")
                .query((rs, rowNum) -> rs.getObject(1, OffsetDateTime.class).toInstant())
                .single();
    }

    public Optional<Cart> findById(UUID tenantId, UUID cartId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + CART_COLUMNS + " FROM public.carts WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", cartId)
                .query(this::mapCart)
                .optional();
    }

    public Optional<Cart> lockByIdForUpdate(UUID tenantId, UUID cartId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + CART_COLUMNS
                        + " FROM public.carts WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", cartId)
                .query(this::mapCart)
                .optional();
    }

    public Optional<Cart> lockByIdForShare(UUID tenantId, UUID cartId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + CART_COLUMNS + " FROM public.carts WHERE tenant_id = :tenantId AND id = :id FOR SHARE")
                .param("tenantId", tenantId)
                .param("id", cartId)
                .query(this::mapCart)
                .optional();
    }

    public List<Cart> lockByIdsAscendingForUpdate(UUID tenantId, List<UUID> cartIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (cartIds == null || cartIds.isEmpty()) {
            return List.of();
        }
        List<UUID> sortedDistinct = cartIds.stream().distinct().sorted().toList();
        return jdbcClient
                .sql("SELECT " + CART_COLUMNS
                        + " FROM public.carts WHERE tenant_id = :tenantId AND id IN (:ids) ORDER BY id ASC FOR UPDATE")
                .param("tenantId", tenantId)
                .param("ids", sortedDistinct)
                .query(this::mapCart)
                .list();
    }

    public Optional<Cart> findByGuestTokenHash(UUID tenantId, String tokenHash) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + CART_COLUMNS
                        + " FROM public.carts WHERE tenant_id = :tenantId AND guest_token_hash = :hash")
                .param("tenantId", tenantId)
                .param("hash", tokenHash)
                .query(this::mapCart)
                .optional();
    }

    public Optional<Cart> lockByGuestTokenHashForUpdate(UUID tenantId, String tokenHash) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + CART_COLUMNS
                        + " FROM public.carts WHERE tenant_id = :tenantId AND guest_token_hash = :hash FOR UPDATE")
                .param("tenantId", tenantId)
                .param("hash", tokenHash)
                .query(this::mapCart)
                .optional();
    }

    public Optional<Cart> findActiveByCustomerId(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(
                        "SELECT " + CART_COLUMNS
                                + " FROM public.carts WHERE tenant_id = :tenantId AND customer_id = :customerId AND status = 'ACTIVE'")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapCart)
                .optional();
    }

    public Optional<Cart> lockActiveByCustomerIdForUpdate(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(
                        "SELECT " + CART_COLUMNS
                                + " FROM public.carts WHERE tenant_id = :tenantId AND customer_id = :customerId AND status = 'ACTIVE' FOR UPDATE")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapCart)
                .optional();
    }

    public Optional<Cart> insertActiveCartIfAbsent(Cart cart) {
        tenantTxExecutor.bindCurrentTransactionToTenant(cart.tenantId());
        return jdbcClient
                .sql("INSERT INTO public.carts ("
                        + "id, tenant_id, customer_id, guest_token_hash, status, applied_coupon_code,"
                        + " merged_into_cart_id, merged_at, anonymized_at, expires_at, version, created_at, updated_at"
                        + ") VALUES ("
                        + ":id, :tenantId, :customerId, :guestTokenHash, :status, :appliedCouponCode,"
                        + " NULL, NULL, NULL, :expiresAt, :version, :createdAt, :updatedAt"
                        + ") ON CONFLICT DO NOTHING RETURNING "
                        + CART_COLUMNS)
                .param("id", cart.id())
                .param("tenantId", cart.tenantId())
                .param("customerId", cart.customerId())
                .param("guestTokenHash", cart.guestTokenHash())
                .param("status", cart.status().name())
                .param("appliedCouponCode", cart.appliedCouponCode())
                .param("expiresAt", toUtc(cart.expiresAt()))
                .param("version", cart.version())
                .param("createdAt", toUtc(cart.createdAt()))
                .param("updatedAt", toUtc(cart.updatedAt()))
                .query(this::mapCart)
                .optional();
    }

    public Cart expireCart(UUID tenantId, UUID cartId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("UPDATE public.carts "
                        + "SET status = 'EXPIRED', applied_coupon_code = NULL, version = version + 1, "
                        + "updated_at = GREATEST(created_at, updated_at, :now) "
                        + "WHERE tenant_id = :tenantId AND id = :id AND status = 'ACTIVE' "
                        + "RETURNING " + CART_COLUMNS)
                .param("tenantId", tenantId)
                .param("id", cartId)
                .param("now", toUtc(now))
                .query(this::mapCart)
                .single();
    }

    public Cart markMergedGuestCart(UUID tenantId, UUID guestCartId, UUID targetCartId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("UPDATE public.carts "
                        + "SET status = 'MERGED', merged_into_cart_id = :targetCartId, merged_at = :now, "
                        + "applied_coupon_code = NULL, version = version + 1, "
                        + "updated_at = GREATEST(created_at, updated_at, :now) "
                        + "WHERE tenant_id = :tenantId AND id = :id AND status = 'ACTIVE' "
                        + "RETURNING " + CART_COLUMNS)
                .param("tenantId", tenantId)
                .param("id", guestCartId)
                .param("targetCartId", targetCartId)
                .param("now", toUtc(now))
                .query(this::mapCart)
                .single();
    }

    public Cart markConverted(UUID tenantId, UUID cartId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("UPDATE public.carts "
                        + "SET status = 'CONVERTED', version = version + 1, "
                        + "updated_at = GREATEST(created_at, updated_at, :now) "
                        + "WHERE tenant_id = :tenantId AND id = :id AND status = 'ACTIVE' "
                        + "RETURNING " + CART_COLUMNS)
                .param("tenantId", tenantId)
                .param("id", cartId)
                .param("now", toUtc(now))
                .query(this::mapCart)
                .single();
    }

    public Cart updateCartCouponAndBump(
            UUID tenantId, UUID cartId, String appliedCouponCode, Instant expiresAt, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("UPDATE public.carts "
                        + "SET applied_coupon_code = :couponCode, expires_at = GREATEST(expires_at, :expiresAt), "
                        + "version = version + 1, updated_at = GREATEST(created_at, updated_at, :now) "
                        + "WHERE tenant_id = :tenantId AND id = :id AND status = 'ACTIVE' "
                        + "RETURNING " + CART_COLUMNS)
                .param("tenantId", tenantId)
                .param("id", cartId)
                .param("couponCode", appliedCouponCode)
                .param("expiresAt", toUtc(expiresAt))
                .param("now", toUtc(now))
                .query(this::mapCart)
                .single();
    }

    public Cart bumpCartVersion(UUID tenantId, UUID cartId, Instant expiresAt, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("UPDATE public.carts "
                        + "SET expires_at = GREATEST(expires_at, :expiresAt), version = version + 1, "
                        + "updated_at = GREATEST(created_at, updated_at, :now) "
                        + "WHERE tenant_id = :tenantId AND id = :id AND status = 'ACTIVE' "
                        + "RETURNING " + CART_COLUMNS)
                .param("tenantId", tenantId)
                .param("id", cartId)
                .param("expiresAt", toUtc(expiresAt))
                .param("now", toUtc(now))
                .query(this::mapCart)
                .single();
    }

    public List<Cart> lockAllCustomerCartsForUpdate(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(
                        "SELECT " + CART_COLUMNS
                                + " FROM public.carts WHERE tenant_id = :tenantId AND customer_id = :customerId ORDER BY id ASC FOR UPDATE")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapCart)
                .list();
    }

    public int deleteAllItemsForCustomer(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("DELETE FROM public.cart_items "
                        + "WHERE tenant_id = :tenantId AND cart_id IN ("
                        + "  SELECT id FROM public.carts WHERE tenant_id = :tenantId AND customer_id = :customerId"
                        + ")")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .update();
    }

    public int anonymizeCustomerCarts(UUID tenantId, UUID customerId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("UPDATE public.carts "
                        + "SET status = 'EXPIRED', customer_id = NULL, applied_coupon_code = NULL, "
                        + "anonymized_at = :now, version = version + 1, "
                        + "updated_at = GREATEST(created_at, updated_at, :now) "
                        + "WHERE tenant_id = :tenantId AND customer_id = :customerId")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("now", toUtc(now))
                .update();
    }

    public List<UUID> findCustomerAndMergedCartIds(UUID tenantId, UUID customerId) {
        return queryCustomerAndMergedCartIds(tenantId, customerId, "");
    }

    public List<UUID> lockCustomerAndMergedCartIdsForUpdate(UUID tenantId, UUID customerId) {
        return queryCustomerAndMergedCartIds(tenantId, customerId, " FOR UPDATE");
    }

    private List<UUID> queryCustomerAndMergedCartIds(UUID tenantId, UUID customerId, String lockClause) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT id FROM public.carts WHERE tenant_id = :tenantId AND ("
                        + "customer_id = :customerId "
                        + "OR merged_into_cart_id IN ("
                        + "  SELECT acct.id FROM public.carts acct WHERE acct.tenant_id = :tenantId AND acct.customer_id = :customerId"
                        + ")) ORDER BY id ASC"
                        + lockClause)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(UUID.class)
                .list();
    }

    public List<CartItem> findItemsByCartId(UUID tenantId, UUID cartId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ITEM_COLUMNS
                        + " FROM public.cart_items WHERE tenant_id = :tenantId AND cart_id = :cartId "
                        + "ORDER BY created_at ASC, id ASC")
                .param("tenantId", tenantId)
                .param("cartId", cartId)
                .query(this::mapItem)
                .list();
    }

    public Optional<CartItem> findItemByIdAndCartId(UUID tenantId, UUID cartId, UUID itemId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ITEM_COLUMNS
                        + " FROM public.cart_items WHERE tenant_id = :tenantId AND cart_id = :cartId AND id = :itemId")
                .param("tenantId", tenantId)
                .param("cartId", cartId)
                .param("itemId", itemId)
                .query(this::mapItem)
                .optional();
    }

    public CartItem insertItem(CartItem item) {
        tenantTxExecutor.bindCurrentTransactionToTenant(item.tenantId());
        return jdbcClient
                .sql("INSERT INTO public.cart_items ("
                        + "id, tenant_id, cart_id, product_id, variant_id, configuration, configuration_hash, "
                        + "quantity, version, created_at, updated_at"
                        + ") VALUES ("
                        + ":id, :tenantId, :cartId, :productId, :variantId, CAST(:config AS jsonb), :configHash, "
                        + ":quantity, :version, :createdAt, :updatedAt"
                        + ") RETURNING " + ITEM_COLUMNS)
                .param("id", item.id())
                .param("tenantId", item.tenantId())
                .param("cartId", item.cartId())
                .param("productId", item.productId())
                .param("variantId", item.variantId())
                .param("config", writeConfig(item.configuration()))
                .param("configHash", item.configurationHash())
                .param("quantity", item.quantity())
                .param("version", item.version())
                .param("createdAt", toUtc(item.createdAt()))
                .param("updatedAt", toUtc(item.updatedAt()))
                .query(this::mapItem)
                .single();
    }

    public CartItem updateItemQuantity(UUID tenantId, UUID cartId, UUID itemId, int quantity, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("UPDATE public.cart_items "
                        + "SET quantity = :quantity, version = version + 1, "
                        + "updated_at = GREATEST(created_at, updated_at, :now) "
                        + "WHERE tenant_id = :tenantId AND cart_id = :cartId AND id = :itemId "
                        + "RETURNING " + ITEM_COLUMNS)
                .param("tenantId", tenantId)
                .param("cartId", cartId)
                .param("itemId", itemId)
                .param("quantity", quantity)
                .param("now", toUtc(now))
                .query(this::mapItem)
                .single();
    }

    public int deleteItem(UUID tenantId, UUID cartId, UUID itemId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("DELETE FROM public.cart_items WHERE tenant_id = :tenantId AND cart_id = :cartId AND id = :id")
                .param("tenantId", tenantId)
                .param("cartId", cartId)
                .param("id", itemId)
                .update();
    }

    public int deleteAllItemsForCart(UUID tenantId, UUID cartId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("DELETE FROM public.cart_items WHERE tenant_id = :tenantId AND cart_id = :cartId")
                .param("tenantId", tenantId)
                .param("cartId", cartId)
                .update();
    }

    private Cart mapCart(ResultSet rs, int rowNum) throws SQLException {
        return new Cart(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getString("guest_token_hash"),
                CartStatus.valueOf(rs.getString("status")),
                rs.getString("applied_coupon_code"),
                rs.getObject("merged_into_cart_id", UUID.class),
                toInstant(rs.getObject("merged_at", OffsetDateTime.class)),
                toInstant(rs.getObject("anonymized_at", OffsetDateTime.class)),
                toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private CartItem mapItem(ResultSet rs, int rowNum) throws SQLException {
        return new CartItem(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("cart_id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getObject("variant_id", UUID.class),
                readConfig(rs.getString("configuration_json")),
                rs.getString("configuration_hash"),
                rs.getInt("quantity"),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private String writeConfig(List<CartStoredSelection> config) {
        try {
            return jsonMapper.writeValueAsString(config == null ? List.of() : config);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize cart item configuration.", ex);
        }
    }

    private List<CartStoredSelection> readConfig(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return Arrays.asList(jsonMapper.readValue(json, CartStoredSelection[].class));
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize cart item configuration.", ex);
        }
    }

    private static OffsetDateTime toUtc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
