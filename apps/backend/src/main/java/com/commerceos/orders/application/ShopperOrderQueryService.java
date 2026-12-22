package com.commerceos.orders.application;

import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.CustomerCheckoutSummary;
import com.commerceos.orders.application.OrderPaymentAccessPort.AuthorizedOrderReadContext;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderAddonView;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderAddressView;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderDetailResponse;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderItemPreview;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderLineView;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderPageResponse;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderStatusEventView;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderSummaryView;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.domain.OrderStatusHistoryEntry;
import com.commerceos.orders.internal.persistence.OrderCursorCodec;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Ownership-enforced shopper order history and immutable detail queries with batched item loading
 * and zero exposure of internal merchant metadata or secret token hashes.
 */
@Service
public class ShopperOrderQueryService {

    private static final int DEFAULT_PAGE_SIZE = 10;
    private static final int MAX_PAGE_SIZE = 50;
    private static final String CURSOR_SCOPE = "SHOPPER_ORDERS";

    private final CustomerReadFacade customerReadFacade;
    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final OrderJdbcRepository orderRepository;
    private final OrderCursorCodec cursorCodec;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ObjectMapper objectMapper;

    public ShopperOrderQueryService(
            CustomerReadFacade customerReadFacade,
            OrderPaymentAccessPort orderPaymentAccessPort,
            OrderJdbcRepository orderRepository,
            OrderCursorCodec cursorCodec,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectMapper objectMapper) {
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public ShopperOrderPageResponse listShopperOrders(
            AuthenticatedActor actor, UUID tenantId, String cursor, Integer limitParam) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (actor == null
                || actor.audience() != AuthAudience.SHOPPER
                || actor.authState() != AuthSessionState.AUTHENTICATED
                || actor.userId() == null
                || !tenantId.equals(actor.tenantId())) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Valid shopper session is required.");
        }
        int limit = resolveLimit(limitParam);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            CustomerCheckoutSummary customer = customerReadFacade
                    .findActiveCustomerForShopper(tenantId, actor.userId())
                    .orElse(null);
            if (customer == null) {
                return new ShopperOrderPageResponse(List.of(), null, false);
            }
            String fingerprint = "cust:" + customer.customerId();
            DecodedCursor decoded = cursorCodec.decodeAndVerifyCursor(cursor, tenantId, CURSOR_SCOPE, fingerprint);
            List<Order> fetched =
                    orderRepository.listShopperOrders(tenantId, customer.customerId(), decoded, limit + 1);
            boolean hasMore = fetched.size() > limit;
            List<Order> pageOrders = hasMore ? fetched.subList(0, limit) : fetched;
            List<UUID> orderIds = pageOrders.stream().map(Order::id).toList();
            Map<UUID, List<OrderItem>> itemsByOrder = orderIds.isEmpty()
                    ? Map.of()
                    : orderRepository.findItemsByOrderIds(tenantId, orderIds).stream()
                            .collect(Collectors.groupingBy(OrderItem::orderId));

            List<ShopperOrderSummaryView> views = pageOrders.stream()
                    .map(o -> toSummaryView(o, itemsByOrder.getOrDefault(o.id(), List.of())))
                    .toList();
            String nextCursor = null;
            if (hasMore && !pageOrders.isEmpty()) {
                Order last = pageOrders.getLast();
                nextCursor = cursorCodec.encodeCursor(tenantId, CURSOR_SCOPE, fingerprint, last.createdAt(), last.id());
            }
            return new ShopperOrderPageResponse(views, nextCursor, hasMore);
        });
    }

    public ShopperOrderDetailResponse getAuthorizedOrderDetail(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, List<String> guestTokens) {
        AuthorizedOrderReadContext auth =
                orderPaymentAccessPort.authorizeOrderRead(actor, tenantId, orderId, guestTokens);
        return buildOrderDetail(tenantId, auth.order());
    }

    public ShopperOrderDetailResponse buildOrderDetail(UUID tenantId, Order order) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<OrderItem> items = orderRepository.findItemsByOrderId(tenantId, order.id());
            List<OrderItemAddon> addons = orderRepository.findAddonsByOrderId(tenantId, order.id());
            Map<UUID, List<OrderItemAddon>> addonsByItemId =
                    addons.stream().collect(Collectors.groupingBy(OrderItemAddon::orderItemId));
            List<OrderStatusHistoryEntry> history = orderRepository.findStatusHistoryByOrderId(tenantId, order.id());
            return toDetailResponse(order, items, addonsByItemId, history);
        });
    }

    private ShopperOrderSummaryView toSummaryView(Order o, List<OrderItem> items) {
        int totalUnits = items.stream().mapToInt(OrderItem::orderedQty).sum();
        List<ShopperOrderItemPreview> previews = items.stream()
                .limit(4)
                .map(i -> new ShopperOrderItemPreview(
                        i.productId(),
                        i.variantId(),
                        i.skuSnapshot(),
                        i.titleSnapshot(),
                        i.optionSignatureSnapshot(),
                        i.orderedQty(),
                        i.lineTotalPaise()))
                .toList();
        return new ShopperOrderSummaryView(
                o.id(),
                o.displayNumber().value(),
                o.status(),
                o.paymentMethod(),
                o.ownershipType(),
                o.currency(),
                o.subtotalPaise(),
                o.discountPaise(),
                o.shippingPaise(),
                o.shippingDiscountPaise(),
                o.codFeePaise(),
                o.taxablePaise(),
                o.taxPaise(),
                o.grandTotalPaise(),
                o.exceptionFlag(),
                totalUnits,
                previews,
                o.createdAt(),
                o.updatedAt());
    }

    private ShopperOrderDetailResponse toDetailResponse(
            Order o,
            List<OrderItem> items,
            Map<UUID, List<OrderItemAddon>> addonsByItemId,
            List<OrderStatusHistoryEntry> history) {
        JsonNode addressNode = readTreeSafe(o.addressSnapshotJson());
        ShopperOrderAddressView deliveryAddress = new ShopperOrderAddressView(
                textOrNull(addressNode, "recipientName"),
                textOrNull(addressNode, "phone"),
                textOrNull(addressNode, "line1"),
                textOrNull(addressNode, "line2"),
                textOrNull(addressNode, "city"),
                textOrNull(addressNode, "stateCode"),
                textOrNull(addressNode, "postalCode"),
                textOrNull(addressNode, "country"));
        JsonNode policyNode = readTreeSafe(o.policySnapshotJson());
        String couponCode = textOrNull(policyNode, "couponCode");

        List<ShopperOrderLineView> lineViews = items.stream()
                .map(item -> {
                    List<ShopperOrderAddonView> addonViews = addonsByItemId.getOrDefault(item.id(), List.of()).stream()
                            .map(a -> new ShopperOrderAddonView(
                                    a.id(),
                                    a.addonCodeSnapshot(),
                                    a.type(),
                                    a.labelSnapshot(),
                                    a.inputValue(),
                                    a.quantity(),
                                    a.pricePaise(),
                                    a.taxPaise()))
                            .toList();
                    long lineTax = item.cgstPaise() + item.sgstPaise() + item.utgstPaise() + item.igstPaise();
                    return new ShopperOrderLineView(
                            item.id(),
                            item.productId(),
                            item.variantId(),
                            item.productSlugSnapshot(),
                            item.skuSnapshot(),
                            item.titleSnapshot(),
                            item.optionSignatureSnapshot(),
                            item.hasAddons(),
                            item.orderedQty(),
                            item.cancelledQty(),
                            item.shippedQty(),
                            item.deliveredQty(),
                            item.returnedQty(),
                            item.replacementQty(),
                            item.refundedQty(),
                            item.unitPricePaise(),
                            item.addonUnitTotalPaise(),
                            item.configuredUnitPricePaise(),
                            item.discountPaise(),
                            item.taxablePaise(),
                            lineTax,
                            item.lineTotalPaise(),
                            addonViews);
                })
                .toList();

        List<ShopperOrderStatusEventView> events = history.stream()
                .map(h -> new ShopperOrderStatusEventView(h.priorStatus(), h.newStatus(), h.reason(), h.occurredAt()))
                .toList();

        return new ShopperOrderDetailResponse(
                o.id(),
                o.displayNumber().value(),
                o.status(),
                o.paymentMethod(),
                o.ownershipType(),
                o.exceptionFlag(),
                o.currency(),
                o.subtotalPaise(),
                o.discountPaise(),
                o.shippingPaise(),
                o.shippingDiscountPaise(),
                o.codFeePaise(),
                o.taxablePaise(),
                o.cgstPaise(),
                o.sgstPaise(),
                o.utgstPaise(),
                o.igstPaise(),
                o.taxPaise(),
                o.grandTotalPaise(),
                couponCode,
                deliveryAddress,
                lineViews,
                events,
                o.confirmedAt(),
                o.cancelledAt(),
                o.completedAt(),
                o.createdAt(),
                o.updatedAt());
    }

    private static int resolveLimit(Integer limitParam) {
        if (limitParam == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (limitParam < 1 || limitParam > MAX_PAGE_SIZE) {
            throw CommerceOsException.validationFailed(
                    "Invalid pagination limit.",
                    List.of(new FieldViolation(
                            "/limit", "limit must be between 1 and " + MAX_PAGE_SIZE, "OUT_OF_RANGE")));
        }
        return limitParam;
    }

    private JsonNode readTreeSafe(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (RuntimeException ex) {
            return objectMapper.createObjectNode();
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull()) ? null : child.asString();
    }
}
