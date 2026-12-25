package com.commerceos.orders.internal.persistence;

import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.domain.OrderNumber;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.domain.OrderStatusHistoryEntry;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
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
 * Parameterized JDBC repository for {@code public.orders}, {@code public.order_items},
 * {@code public.order_item_addons}, and append-only {@code public.order_status_history}.
 */
@Repository
public class OrderJdbcRepository {

    private static final String ORDER_COLUMNS = """
            id, tenant_id, display_number, customer_id, quote_id, cart_id, coupon_id,
            stock_reservation_group_id, coupon_redemption_id, parent_order_id, exchange_id,
            payment_method, is_test, guest_access_hash, guest_access_expires_at,
            historical_customer_excluded, contact_snapshot::text AS contact_snapshot_json,
            address_snapshot::text AS address_snapshot_json, policy_snapshot::text AS policy_snapshot_json,
            currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
            cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
            tax_paise, grand_total_paise, status, exception_flag, anonymized_at,
            reservation_expires_at, confirmed_at, expired_at, cancelled_at, completed_at,
            version, created_at, updated_at
            """;

    private static final String ITEM_COLUMNS = """
            id, tenant_id, order_id, product_id, variant_id, cart_line_id,
            product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot,
            options_snapshot::text AS options_snapshot_json, hsn_code, tax_class, tax_rule_id,
            tax_rule_version, gst_rate_bps, cod_allowed_snapshot, ordered_qty, allocated_qty,
            cancelled_qty, shipped_qty, delivered_qty, returned_qty, replacement_qty, refunded_qty,
            unit_price_paise, addon_unit_total_paise, configured_unit_price_paise, addon_total_paise,
            line_subtotal_paise, discount_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise,
            igst_paise, shipping_paise, line_total_paise, has_addons, created_at
            """;

    private static final String ADDON_COLUMNS = """
            a.id, a.tenant_id, a.order_item_id, a.addon_definition_id, a.addon_code_snapshot,
            a.type, a.label_snapshot, a.input_value, a.configuration_hash_snapshot, a.quantity,
            a.price_paise, a.tax_paise, a.component_variant_id_snapshot, a.component_units_per_item,
            a.created_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public OrderJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record MerchantOrderFilter(
            OrderStatus status,
            OrderPaymentMethod paymentMethod,
            String searchDisplayNumberPrefix,
            Instant createdFrom,
            Instant createdTo,
            UUID customerId) {}

    public Instant dbClockNow(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT clock_timestamp()")
                .query((rs, rowNum) -> rs.getObject(1, OffsetDateTime.class).toInstant())
                .single();
    }

    public void insertOrder(Order o) {
        Objects.requireNonNull(o, "order must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(o.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.orders (
                            id, tenant_id, display_number, customer_id, quote_id, cart_id, coupon_id,
                            stock_reservation_group_id, coupon_redemption_id, parent_order_id, exchange_id,
                            payment_method, is_test, guest_access_hash, guest_access_expires_at,
                            historical_customer_excluded, contact_snapshot, address_snapshot, policy_snapshot,
                            currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                            cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                            tax_paise, grand_total_paise, status, exception_flag, anonymized_at,
                            reservation_expires_at, confirmed_at, expired_at, cancelled_at, completed_at,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :displayNumber, :customerId, :quoteId, :cartId, :couponId,
                            :stockResGroupId, :couponRedemptionId, :parentOrderId, :exchangeId,
                            :paymentMethod, :isTest, :guestAccessHash, :guestAccessExpiresAt,
                            :histExcluded, cast(:contactSnap as jsonb), cast(:addressSnap as jsonb),
                            cast(:policySnap as jsonb), :currency, :subtotal, :discount, :shipping,
                            :shippingDiscount, :codFee, :taxable, :cgst, :sgst, :utgst, :igst,
                            :taxTotal, :grandTotal, :status, :exceptionFlag, :anonAt,
                            :resExpiresAt, :confirmedAt, :expiredAt, :cancelledAt, :completedAt,
                            :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", o.id())
                .param("tenantId", o.tenantId())
                .param("displayNumber", o.displayNumber().value())
                .param("customerId", o.customerId())
                .param("quoteId", o.quoteId())
                .param("cartId", o.cartId())
                .param("couponId", o.couponId())
                .param("stockResGroupId", o.stockReservationGroupId())
                .param("couponRedemptionId", o.couponRedemptionId())
                .param("parentOrderId", o.parentOrderId())
                .param("exchangeId", o.exchangeId())
                .param("paymentMethod", o.paymentMethod().name())
                .param("isTest", o.testOrder())
                .param("guestAccessHash", o.guestAccessHash())
                .param("guestAccessExpiresAt", utc(o.guestAccessExpiresAt()))
                .param("histExcluded", o.historicalCustomerExcluded())
                .param("contactSnap", o.contactSnapshotJson())
                .param("addressSnap", o.addressSnapshotJson())
                .param("policySnap", o.policySnapshotJson())
                .param("currency", o.currency())
                .param("subtotal", o.subtotalPaise())
                .param("discount", o.discountPaise())
                .param("shipping", o.shippingPaise())
                .param("shippingDiscount", o.shippingDiscountPaise())
                .param("codFee", o.codFeePaise())
                .param("taxable", o.taxablePaise())
                .param("cgst", o.cgstPaise())
                .param("sgst", o.sgstPaise())
                .param("utgst", o.utgstPaise())
                .param("igst", o.igstPaise())
                .param("taxTotal", o.taxPaise())
                .param("grandTotal", o.grandTotalPaise())
                .param("status", o.status().name())
                .param("exceptionFlag", o.exceptionFlag())
                .param("anonAt", utc(o.anonymizedAt()))
                .param("resExpiresAt", utc(o.reservationExpiresAt()))
                .param("confirmedAt", utc(o.confirmedAt()))
                .param("expiredAt", utc(o.expiredAt()))
                .param("cancelledAt", utc(o.cancelledAt()))
                .param("completedAt", utc(o.completedAt()))
                .param("version", o.version())
                .param("createdAt", utc(o.createdAt()))
                .param("updatedAt", utc(o.updatedAt()))
                .update();
    }

    public void insertOrderItems(UUID tenantId, List<OrderItem> items) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        for (OrderItem item : items) {
            insertSingleOrderItem(item);
        }
    }

    private void insertSingleOrderItem(OrderItem item) {
        jdbcClient
                .sql("""
                        INSERT INTO public.order_items (
                            id, tenant_id, order_id, product_id, variant_id, cart_line_id,
                            product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot,
                            options_snapshot, hsn_code, tax_class, tax_rule_id, tax_rule_version,
                            gst_rate_bps, cod_allowed_snapshot, ordered_qty, allocated_qty,
                            cancelled_qty, shipped_qty, delivered_qty, returned_qty, replacement_qty,
                            refunded_qty, unit_price_paise, addon_unit_total_paise,
                            configured_unit_price_paise, addon_total_paise, line_subtotal_paise,
                            discount_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise,
                            igst_paise, shipping_paise, line_total_paise, has_addons, created_at
                        ) VALUES (
                            :id, :tenantId, :orderId, :productId, :variantId, :cartLineId,
                            :slug, :sku, :title, :optSig, cast(:opts as jsonb), :hsn, :taxClass,
                            :taxRuleId, :taxRuleVer, :gstBps, :codAllowed, :orderedQty, :allocQty,
                            :cancelQty, :shipQty, :delivQty, :retQty, :replQty, :refQty,
                            :unitPrice, :addonUnit, :cfgUnit, :addonTotal, :lineSubtotal,
                            :discount, :taxable, :cgst, :sgst, :utgst, :igst, :shipping, :lineTotal,
                            :hasAddons, :createdAt
                        )
                        """)
                .param("id", item.id())
                .param("tenantId", item.tenantId())
                .param("orderId", item.orderId())
                .param("productId", item.productId())
                .param("variantId", item.variantId())
                .param("cartLineId", item.cartLineId())
                .param("slug", item.productSlugSnapshot())
                .param("sku", item.skuSnapshot())
                .param("title", item.titleSnapshot())
                .param("optSig", item.optionSignatureSnapshot())
                .param("opts", item.optionsSnapshotJson())
                .param("hsn", item.hsnCode())
                .param("taxClass", item.taxClass())
                .param("taxRuleId", item.taxRuleId())
                .param("taxRuleVer", item.taxRuleVersion())
                .param("gstBps", item.gstRateBps())
                .param("codAllowed", item.codAllowedSnapshot())
                .param("orderedQty", item.orderedQty())
                .param("allocQty", item.allocatedQty())
                .param("cancelQty", item.cancelledQty())
                .param("shipQty", item.shippedQty())
                .param("delivQty", item.deliveredQty())
                .param("retQty", item.returnedQty())
                .param("replQty", item.replacementQty())
                .param("refQty", item.refundedQty())
                .param("unitPrice", item.unitPricePaise())
                .param("addonUnit", item.addonUnitTotalPaise())
                .param("cfgUnit", item.configuredUnitPricePaise())
                .param("addonTotal", item.addonTotalPaise())
                .param("lineSubtotal", item.lineSubtotalPaise())
                .param("discount", item.discountPaise())
                .param("taxable", item.taxablePaise())
                .param("cgst", item.cgstPaise())
                .param("sgst", item.sgstPaise())
                .param("utgst", item.utgstPaise())
                .param("igst", item.igstPaise())
                .param("shipping", item.shippingPaise())
                .param("lineTotal", item.lineTotalPaise())
                .param("hasAddons", item.hasAddons())
                .param("createdAt", utc(item.createdAt()))
                .update();
    }

    public void insertOrderItemAddons(UUID tenantId, List<OrderItemAddon> addons) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        for (OrderItemAddon addon : addons) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.order_item_addons (
                                id, tenant_id, order_item_id, addon_definition_id, addon_code_snapshot,
                                type, label_snapshot, input_value, configuration_hash_snapshot, quantity,
                                price_paise, tax_paise, component_variant_id_snapshot,
                                component_units_per_item, created_at
                            ) VALUES (
                                :id, :tenantId, :itemId, :defId, :code, :type, :label, :inputValue,
                                :cfgHash, :qty, :price, :tax, :compVarId, :compUnits, :createdAt
                            )
                            """)
                    .param("id", addon.id())
                    .param("tenantId", addon.tenantId())
                    .param("itemId", addon.orderItemId())
                    .param("defId", addon.addonDefinitionId())
                    .param("code", addon.addonCodeSnapshot())
                    .param("type", addon.type().name())
                    .param("label", addon.labelSnapshot())
                    .param("inputValue", addon.inputValue())
                    .param("cfgHash", addon.configurationHashSnapshot())
                    .param("qty", addon.quantity())
                    .param("price", addon.pricePaise())
                    .param("tax", addon.taxPaise())
                    .param("compVarId", addon.componentVariantIdSnapshot())
                    .param("compUnits", addon.componentUnitsPerItem())
                    .param("createdAt", utc(addon.createdAt()))
                    .update();
        }
    }

    public void insertStatusHistory(OrderStatusHistoryEntry entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(entry.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.order_status_history (
                            id, tenant_id, order_id, prior_status, new_status, actor,
                            actor_type, reason, occurred_at, correlation_id
                        ) VALUES (
                            :id, :tenantId, :orderId, :priorStatus, :newStatus, :actor,
                            :actorType, :reason, :occurredAt, :correlationId
                        )
                        """)
                .param("id", entry.id())
                .param("tenantId", entry.tenantId())
                .param("orderId", entry.orderId())
                .param(
                        "priorStatus",
                        entry.priorStatus() == null ? null : entry.priorStatus().name())
                .param("newStatus", entry.newStatus().name())
                .param("actor", entry.actor())
                .param("actorType", entry.actorType().name())
                .param("reason", entry.reason())
                .param("occurredAt", utc(entry.occurredAt()))
                .param("correlationId", entry.correlationId())
                .update();
    }

    public int attachReservations(
            UUID tenantId,
            UUID orderId,
            UUID stockReservationGroupId,
            Instant reservationExpiresAt,
            UUID couponRedemptionId,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.orders
                        SET stock_reservation_group_id = :stockResGroupId,
                            reservation_expires_at = :resExpiresAt,
                            coupon_redemption_id = :couponRedemptionId,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :orderId
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("stockResGroupId", stockReservationGroupId)
                .param("resExpiresAt", utc(reservationExpiresAt))
                .param("couponRedemptionId", couponRedemptionId)
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public Optional<Order> findById(UUID tenantId, UUID orderId) {
        return queryOrderById(tenantId, orderId, "");
    }

    public Optional<Order> lockByIdForUpdate(UUID tenantId, UUID orderId) {
        return queryOrderById(tenantId, orderId, " FOR UPDATE");
    }

    public Optional<Order> lockByIdForShare(UUID tenantId, UUID orderId) {
        return queryOrderById(tenantId, orderId, " FOR SHARE");
    }

    public List<OrderItem> lockItemsByOrderIdForUpdate(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ITEM_COLUMNS
                        + " FROM public.order_items WHERE tenant_id = :tenantId AND order_id = :orderId"
                        + " ORDER BY id ASC FOR UPDATE")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapOrderItem)
                .list();
    }

    public int markAllItemsAllocated(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.order_items
                        SET allocated_qty = ordered_qty
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .update();
    }

    public int updateStockReservationGroupForRecovery(
            UUID tenantId, UUID orderId, UUID recoveredGroupId, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.orders
                        SET stock_reservation_group_id = :recoveredGroupId,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :orderId
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("recoveredGroupId", recoveredGroupId)
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int markExceptionFlag(UUID tenantId, UUID orderId, boolean exceptionFlag, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.orders
                        SET exception_flag = :exceptionFlag,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :orderId
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("exceptionFlag", exceptionFlag)
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int transitionToConfirmed(
            UUID tenantId,
            UUID orderId,
            OrderStatus expectedFromStatus,
            long expectedVersion,
            Instant confirmedAt,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.orders
                        SET status = 'CONFIRMED',
                            confirmed_at = COALESCE(confirmed_at, :confirmedAt),
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :orderId
                          AND status = :expectedFromStatus
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("expectedFromStatus", expectedFromStatus.name())
                .param("expectedVersion", expectedVersion)
                .param("confirmedAt", utc(confirmedAt))
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int incrementItemShippedQty(UUID tenantId, UUID orderId, UUID orderItemId, int deltaQty) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.order_items
                        SET shipped_qty = shipped_qty + :deltaQty
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND id = :orderItemId
                          AND shipped_qty + :deltaQty <= allocated_qty
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("orderItemId", orderItemId)
                .param("deltaQty", deltaQty)
                .update();
    }

    public int incrementItemDeliveredQty(UUID tenantId, UUID orderId, UUID orderItemId, int deltaQty) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.order_items
                        SET delivered_qty = delivered_qty + :deltaQty
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND id = :orderItemId
                          AND delivered_qty + :deltaQty <= shipped_qty
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("orderItemId", orderItemId)
                .param("deltaQty", deltaQty)
                .update();
    }

    /** Applies physically inspected return quantity only after a durable return disposition commits. */
    public int incrementItemReturnedQty(UUID tenantId, UUID orderId, UUID orderItemId, int deltaQty) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.order_items
                        SET returned_qty = returned_qty + :deltaQty
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND id = :orderItemId
                          AND :deltaQty > 0
                          AND returned_qty + :deltaQty <= shipped_qty
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("orderItemId", orderItemId)
                .param("deltaQty", deltaQty)
                .update();
    }

    public int incrementItemReplacementQty(UUID tenantId, UUID orderId, UUID orderItemId, int deltaQty) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.order_items
                        SET replacement_qty = replacement_qty + :deltaQty
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND id = :orderItemId
                          AND :deltaQty > 0
                          AND replacement_qty + :deltaQty <= returned_qty
                          AND replacement_qty + refunded_qty + :deltaQty <= returned_qty + cancelled_qty
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("orderItemId", orderItemId)
                .param("deltaQty", deltaQty)
                .update();
    }

    public int incrementItemRefundedQty(
            UUID tenantId, UUID orderId, UUID orderItemId, int deltaQty, boolean requireReturnedUnitsOnly) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String upperBoundClause = requireReturnedUnitsOnly
                ? "AND replacement_qty + refunded_qty + :deltaQty <= returned_qty"
                : "AND replacement_qty + refunded_qty + :deltaQty <= returned_qty + cancelled_qty";
        return jdbcClient
                .sql("""
                        UPDATE public.order_items
                        SET refunded_qty = refunded_qty + :deltaQty
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND id = :orderItemId
                          AND :deltaQty > 0
                          AND refunded_qty + :deltaQty <= ordered_qty
                        """ + upperBoundClause)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("orderItemId", orderItemId)
                .param("deltaQty", deltaQty)
                .update();
    }

    public int decrementItemRefundedQty(UUID tenantId, UUID orderId, UUID orderItemId, int deltaQty) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.order_items
                        SET refunded_qty = refunded_qty - :deltaQty
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND id = :orderItemId
                          AND :deltaQty > 0
                          AND refunded_qty >= :deltaQty
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("orderItemId", orderItemId)
                .param("deltaQty", deltaQty)
                .update();
    }

    public int decrementItemReplacementQty(UUID tenantId, UUID orderId, UUID orderItemId, int deltaQty) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.order_items
                        SET replacement_qty = replacement_qty - :deltaQty
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND id = :orderItemId
                          AND :deltaQty > 0
                          AND replacement_qty >= :deltaQty
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("orderItemId", orderItemId)
                .param("deltaQty", deltaQty)
                .update();
    }

    public int incrementItemCancelledQty(UUID tenantId, UUID orderId, UUID orderItemId, int deltaQty) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.order_items
                        SET cancelled_qty = cancelled_qty + :deltaQty,
                            allocated_qty = CASE WHEN allocated_qty >= :deltaQty THEN allocated_qty - :deltaQty
                                                 ELSE allocated_qty END
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND id = :orderItemId
                          AND :deltaQty > 0
                          AND (allocated_qty = 0 OR allocated_qty >= :deltaQty)
                          AND cancelled_qty + :deltaQty <= ordered_qty
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("orderItemId", orderItemId)
                .param("deltaQty", deltaQty)
                .update();
    }

    public int transitionToCancelled(
            UUID tenantId, UUID orderId, OrderStatus expectedFromStatus, long expectedVersion, Instant cancelledAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.orders
                        SET status = 'CANCELLED',
                            cancelled_at = COALESCE(cancelled_at, :cancelledAt),
                            version = version + 1,
                            updated_at = :cancelledAt
                        WHERE tenant_id = :tenantId
                          AND id = :orderId
                          AND status = :expectedFromStatus
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("expectedFromStatus", expectedFromStatus.name())
                .param("expectedVersion", expectedVersion)
                .param("cancelledAt", utc(cancelledAt))
                .update();
    }

    public int transitionFulfilmentStatus(
            UUID tenantId,
            UUID orderId,
            OrderStatus expectedFromStatus,
            OrderStatus nextStatus,
            long expectedVersion,
            Instant completedAt,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.orders
                        SET status = :nextStatus,
                            completed_at = COALESCE(completed_at, :completedAt),
                            version = version + 1,
                            updated_at = GREATEST(created_at, updated_at, :updatedAt)
                        WHERE tenant_id = :tenantId
                          AND id = :orderId
                          AND status = :expectedFromStatus
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("expectedFromStatus", expectedFromStatus.name())
                .param("nextStatus", nextStatus.name())
                .param("expectedVersion", expectedVersion)
                .param("completedAt", utc(completedAt))
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public boolean isCouponRedemptionActive(UUID tenantId, UUID couponRedemptionId, Instant dbNow) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean active = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM public.coupon_redemptions
                            WHERE tenant_id = :tid
                              AND id = :rid
                              AND state = 'RESERVED'
                              AND expires_at > :now
                        )
                        """)
                .param("tid", tenantId)
                .param("rid", couponRedemptionId)
                .param("now", utc(dbNow))
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(active);
    }

    public Optional<Order> findByQuoteId(UUID tenantId, UUID quoteId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ORDER_COLUMNS + " FROM public.orders WHERE tenant_id = :tenantId AND quote_id = :qid")
                .param("tenantId", tenantId)
                .param("qid", quoteId)
                .query(this::mapOrder)
                .optional();
    }

    public Optional<Order> findByDisplayNumber(UUID tenantId, String displayNumber) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (displayNumber == null || displayNumber.isBlank()) {
            return Optional.empty();
        }
        return jdbcClient
                .sql("SELECT "
                        + ORDER_COLUMNS
                        + " FROM public.orders WHERE tenant_id = :tenantId"
                        + " AND upper(display_number) = upper(:displayNumber)")
                .param("tenantId", tenantId)
                .param("displayNumber", displayNumber.trim())
                .query(this::mapOrder)
                .optional();
    }

    public List<Order> listShopperOrders(UUID tenantId, UUID customerId, DecodedCursor cursor, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ORDER_COLUMNS + """
                        FROM public.orders
                        WHERE tenant_id = :tenantId
                          AND customer_id = :customerId
                          AND historical_customer_excluded = false
                          AND (
                              CAST(:cursorCreatedAt AS timestamptz) IS NULL
                              OR (created_at, id) < (:cursorCreatedAt, CAST(:cursorId AS uuid))
                          )
                        ORDER BY created_at DESC, id DESC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("cursorCreatedAt", cursor == null ? null : utc(cursor.timestamp()))
                .param("cursorId", cursor == null ? null : cursor.id())
                .param("limit", limitPlusOne)
                .query(this::mapOrder)
                .list();
    }

    public List<OrderItem> findItemsByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ITEM_COLUMNS
                        + " FROM public.order_items WHERE tenant_id = :tenantId AND order_id = :orderId"
                        + " ORDER BY created_at ASC, id ASC")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapOrderItem)
                .list();
    }

    public List<OrderItemAddon> findAddonsByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ADDON_COLUMNS
                        + " FROM public.order_item_addons a"
                        + " JOIN public.order_items i ON i.tenant_id = a.tenant_id AND i.id = a.order_item_id"
                        + " WHERE a.tenant_id = :tenantId AND i.order_id = :orderId"
                        + " ORDER BY a.created_at ASC, a.id ASC")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapAddon)
                .list();
    }

    public List<OrderItem> findItemsByOrderIds(UUID tenantId, List<UUID> orderIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (orderIds == null || orderIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("SELECT " + ITEM_COLUMNS
                        + " FROM public.order_items WHERE tenant_id = :tenantId AND order_id IN (:orderIds)"
                        + " ORDER BY created_at ASC, id ASC")
                .param("tenantId", tenantId)
                .param("orderIds", orderIds)
                .query(this::mapOrderItem)
                .list();
    }

    public List<OrderItemAddon> findAddonsByOrderIds(UUID tenantId, List<UUID> orderIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (orderIds == null || orderIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("SELECT " + ADDON_COLUMNS
                        + " FROM public.order_item_addons a"
                        + " JOIN public.order_items i ON i.tenant_id = a.tenant_id AND i.id = a.order_item_id"
                        + " WHERE a.tenant_id = :tenantId AND i.order_id IN (:orderIds)"
                        + " ORDER BY a.created_at ASC, a.id ASC")
                .param("tenantId", tenantId)
                .param("orderIds", orderIds)
                .query(this::mapAddon)
                .list();
    }

    public List<OrderStatusHistoryEntry> findStatusHistoryByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, order_id, prior_status, new_status, actor,
                               actor_type, reason, occurred_at, correlation_id
                        FROM public.order_status_history
                        WHERE tenant_id = :tenantId AND order_id = :orderId
                        ORDER BY occurred_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapHistoryEntry)
                .list();
    }

    public List<Order> listMerchantOrders(
            UUID tenantId, MerchantOrderFilter filter, DecodedCursor cursor, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        MerchantOrderFilter active =
                filter == null ? new MerchantOrderFilter(null, null, null, null, null, null) : filter;
        String prefix = resolvePrefix(active.searchDisplayNumberPrefix());
        return jdbcClient
                .sql("SELECT " + ORDER_COLUMNS + """
                        FROM public.orders
                        WHERE tenant_id = :tenantId
                          AND (CAST(:status AS varchar) IS NULL OR status = :status)
                          AND (CAST(:paymentMethod AS varchar) IS NULL OR payment_method = :paymentMethod)
                          AND (CAST(:displayPrefix AS varchar) IS NULL OR display_number ILIKE :displayPrefix)
                          AND (CAST(:createdFrom AS timestamptz) IS NULL OR created_at >= :createdFrom)
                          AND (CAST(:createdTo AS timestamptz) IS NULL OR created_at <= :createdTo)
                          AND (CAST(:customerId AS uuid) IS NULL OR customer_id = CAST(:customerId AS uuid))
                          AND (
                              CAST(:cursorCreatedAt AS timestamptz) IS NULL
                              OR (created_at, id) < (:cursorCreatedAt, CAST(:cursorId AS uuid))
                          )
                        ORDER BY created_at DESC, id DESC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param(
                        "status",
                        active.status() == null ? null : active.status().name())
                .param(
                        "paymentMethod",
                        active.paymentMethod() == null
                                ? null
                                : active.paymentMethod().name())
                .param("displayPrefix", prefix)
                .param("createdFrom", utc(active.createdFrom()))
                .param("createdTo", utc(active.createdTo()))
                .param("customerId", active.customerId())
                .param("cursorCreatedAt", cursor == null ? null : utc(cursor.timestamp()))
                .param("cursorId", cursor == null ? null : cursor.id())
                .param("limit", limitPlusOne)
                .query(this::mapOrder)
                .list();
    }

    private static String resolvePrefix(String rawPrefix) {
        return rawPrefix == null || rawPrefix.isBlank() ? null : rawPrefix.trim() + "%";
    }

    public List<Order> findByCustomerForPrivacyExport(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ORDER_COLUMNS
                        + " FROM public.orders WHERE tenant_id = :tenantId AND customer_id = :customerId"
                        + " ORDER BY created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapOrder)
                .list();
    }

    public List<Order> lockByCustomerForPrivacyErasure(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ORDER_COLUMNS
                        + " FROM public.orders WHERE tenant_id = :tenantId AND customer_id = :customerId"
                        + " ORDER BY id ASC FOR UPDATE")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapOrder)
                .list();
    }

    public int linkVerifiedCustomer(UUID tenantId, UUID orderId, UUID customerId, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.orders
                        SET customer_id = :customerId,
                            guest_access_hash = NULL,
                            guest_access_expires_at = NULL,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :orderId
                          AND customer_id IS NULL
                          AND historical_customer_excluded = false
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("customerId", customerId)
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int anonymizeOrderPii(
            UUID tenantId, UUID orderId, String erasedContactJson, String erasedAddressJson, Instant occurredAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.orders
                        SET customer_id = NULL,
                            guest_access_hash = NULL,
                            guest_access_expires_at = NULL,
                            historical_customer_excluded = true,
                            contact_snapshot = cast(:contactSnap as jsonb),
                            address_snapshot = cast(:addressSnap as jsonb),
                            anonymized_at = COALESCE(anonymized_at, :occurredAt),
                            version = version + 1,
                            updated_at = :occurredAt
                        WHERE tenant_id = :tenantId
                          AND id = :orderId
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("contactSnap", erasedContactJson)
                .param("addressSnap", erasedAddressJson)
                .param("occurredAt", utc(occurredAt))
                .update();
    }

    public int anonymizePersonalAddonsForOrder(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.order_item_addons a
                        SET input_value = '[ERASED]',
                            configuration_hash_snapshot = CASE
                                WHEN a.configuration_hash_snapshot IS NULL THEN NULL
                                ELSE repeat('0', 64)
                            END
                        FROM public.order_items i
                        WHERE a.tenant_id = :tenantId
                          AND i.tenant_id = a.tenant_id
                          AND i.id = a.order_item_id
                          AND i.order_id = :orderId
                          AND a.type IN ('TEXT', 'NUMBER')
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .update();
    }

    private Optional<Order> queryOrderById(UUID tenantId, UUID orderId, String lockSuffix) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ORDER_COLUMNS
                        + " FROM public.orders WHERE tenant_id = :tenantId AND id = :id"
                        + lockSuffix)
                .param("tenantId", tenantId)
                .param("id", orderId)
                .query(this::mapOrder)
                .optional();
    }

    private Order mapOrder(ResultSet rs, int rowNum) throws SQLException {
        return new Order(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                new OrderNumber(rs.getString("display_number")),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("quote_id", UUID.class),
                rs.getObject("cart_id", UUID.class),
                rs.getObject("coupon_id", UUID.class),
                rs.getObject("stock_reservation_group_id", UUID.class),
                rs.getObject("coupon_redemption_id", UUID.class),
                rs.getObject("parent_order_id", UUID.class),
                rs.getObject("exchange_id", UUID.class),
                OrderPaymentMethod.valueOf(rs.getString("payment_method")),
                rs.getBoolean("is_test"),
                rs.getString("guest_access_hash"),
                toInstant(rs.getObject("guest_access_expires_at", OffsetDateTime.class)),
                rs.getBoolean("historical_customer_excluded"),
                rs.getString("contact_snapshot_json"),
                rs.getString("address_snapshot_json"),
                rs.getString("policy_snapshot_json"),
                rs.getString("currency"),
                rs.getLong("subtotal_paise"),
                rs.getLong("discount_paise"),
                rs.getLong("shipping_paise"),
                rs.getLong("shipping_discount_paise"),
                rs.getLong("cod_fee_paise"),
                rs.getLong("taxable_paise"),
                rs.getLong("cgst_paise"),
                rs.getLong("sgst_paise"),
                rs.getLong("utgst_paise"),
                rs.getLong("igst_paise"),
                rs.getLong("tax_paise"),
                rs.getLong("grand_total_paise"),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getBoolean("exception_flag"),
                toInstant(rs.getObject("anonymized_at", OffsetDateTime.class)),
                toInstant(rs.getObject("reservation_expires_at", OffsetDateTime.class)),
                toInstant(rs.getObject("confirmed_at", OffsetDateTime.class)),
                toInstant(rs.getObject("expired_at", OffsetDateTime.class)),
                toInstant(rs.getObject("cancelled_at", OffsetDateTime.class)),
                toInstant(rs.getObject("completed_at", OffsetDateTime.class)),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private OrderItem mapOrderItem(ResultSet rs, int rowNum) throws SQLException {
        return new OrderItem(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getObject("variant_id", UUID.class),
                rs.getString("cart_line_id"),
                rs.getString("product_slug_snapshot"),
                rs.getString("sku_snapshot"),
                rs.getString("title_snapshot"),
                rs.getString("option_signature_snapshot"),
                rs.getString("options_snapshot_json"),
                rs.getString("hsn_code"),
                rs.getString("tax_class"),
                rs.getObject("tax_rule_id", UUID.class),
                rs.getObject("tax_rule_version", Long.class),
                rs.getInt("gst_rate_bps"),
                rs.getBoolean("cod_allowed_snapshot"),
                rs.getInt("ordered_qty"),
                rs.getInt("allocated_qty"),
                rs.getInt("cancelled_qty"),
                rs.getInt("shipped_qty"),
                rs.getInt("delivered_qty"),
                rs.getInt("returned_qty"),
                rs.getInt("replacement_qty"),
                rs.getInt("refunded_qty"),
                rs.getLong("unit_price_paise"),
                rs.getLong("addon_unit_total_paise"),
                rs.getLong("configured_unit_price_paise"),
                rs.getLong("addon_total_paise"),
                rs.getLong("line_subtotal_paise"),
                rs.getLong("discount_paise"),
                rs.getLong("taxable_paise"),
                rs.getLong("cgst_paise"),
                rs.getLong("sgst_paise"),
                rs.getLong("utgst_paise"),
                rs.getLong("igst_paise"),
                rs.getLong("shipping_paise"),
                rs.getLong("line_total_paise"),
                rs.getBoolean("has_addons"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    }

    private OrderItemAddon mapAddon(ResultSet rs, int rowNum) throws SQLException {
        return new OrderItemAddon(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_item_id", UUID.class),
                rs.getObject("addon_definition_id", UUID.class),
                rs.getString("addon_code_snapshot"),
                OrderAddonType.valueOf(rs.getString("type")),
                rs.getString("label_snapshot"),
                rs.getString("input_value"),
                rs.getString("configuration_hash_snapshot"),
                rs.getInt("quantity"),
                rs.getLong("price_paise"),
                rs.getLong("tax_paise"),
                rs.getObject("component_variant_id_snapshot", UUID.class),
                rs.getInt("component_units_per_item"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    }

    private OrderStatusHistoryEntry mapHistoryEntry(ResultSet rs, int rowNum) throws SQLException {
        String priorRaw = rs.getString("prior_status");
        return new OrderStatusHistoryEntry(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                priorRaw == null ? null : OrderStatus.valueOf(priorRaw),
                OrderStatus.valueOf(rs.getString("new_status")),
                rs.getString("actor"),
                ActorType.valueOf(rs.getString("actor_type")),
                rs.getString("reason"),
                toInstant(rs.getObject("occurred_at", OffsetDateTime.class)),
                rs.getString("correlation_id"));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    public List<Order> listOrdersForAnalyticsBackfill(
            UUID tenantId, Instant cursorCreatedAt, UUID cursorId, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ORDER_COLUMNS
                        + " FROM public.orders"
                        + " WHERE tenant_id = :tenantId"
                        + " AND status NOT IN ('PENDING_PAYMENT', 'EXPIRED')"
                        + " AND (CAST(:cursorCreatedAt AS timestamptz) IS NULL"
                        + "   OR (created_at, id) > (:cursorCreatedAt, CAST(:cursorId AS uuid)))"
                        + " ORDER BY created_at ASC, id ASC"
                        + " LIMIT :limit")
                .param("tenantId", tenantId)
                .param("cursorCreatedAt", utc(cursorCreatedAt))
                .param("cursorId", cursorId)
                .param("limit", limit)
                .query(this::mapOrder)
                .list();
    }
}
