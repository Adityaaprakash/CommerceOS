package com.commerceos.orders.application;

import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.domain.OrderStatusHistoryEntry;
import com.commerceos.orders.internal.persistence.OrderCursorCodec;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository.MerchantOrderFilter;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Read-only application query service for order status checks and merchant order directory/detail
 * projections using batched SQL queries with zero N+1 item/addon loading.
 */
@Service
public class OrderReadService {

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;
    private static final String CURSOR_SCOPE = "MERCHANT_ORDERS";

    private final OrderJdbcRepository orderRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final OrderCursorCodec cursorCodec;

    public OrderReadService(
            OrderJdbcRepository orderRepository,
            TenantTransactionExecutor tenantTxExecutor,
            OrderCursorCodec cursorCodec) {
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
    }

    public record OrderDetailProjection(
            Order order,
            List<OrderItem> items,
            Map<UUID, List<OrderItemAddon>> addonsByItemId,
            List<OrderStatusHistoryEntry> history) {}

    public record OrderSummaryPage(List<Order> items, String nextCursor, boolean hasMore) {}

    public Optional<Order> findById(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> orderRepository.findById(tenantId, orderId));
    }

    public Optional<Order> findByQuoteId(UUID tenantId, UUID quoteId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(quoteId, "quoteId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> orderRepository.findByQuoteId(tenantId, quoteId));
    }

    public Instant dbClockNow(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return orderRepository.dbClockNow(tenantId);
    }

    public List<UUID> lockOrderIdsForCustomerPrivacy(UUID tenantId, UUID customerId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return orderRepository.lockByCustomerForPrivacyErasure(tenantId, customerId).stream()
                .map(Order::id)
                .toList();
    }

    public OrderDetailProjection getOrderDetail(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Order order = orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            List<OrderItem> items = orderRepository.findItemsByOrderId(tenantId, orderId);
            List<OrderItemAddon> addons = orderRepository.findAddonsByOrderId(tenantId, orderId);
            Map<UUID, List<OrderItemAddon>> addonsByItemId =
                    addons.stream().collect(Collectors.groupingBy(OrderItemAddon::orderItemId));
            List<OrderStatusHistoryEntry> history = orderRepository.findStatusHistoryByOrderId(tenantId, orderId);
            return new OrderDetailProjection(order, items, addonsByItemId, history);
        });
    }

    public OrderSummaryPage listMerchantOrders(
            UUID tenantId,
            OrderStatus status,
            OrderPaymentMethod paymentMethod,
            String searchDisplayNumber,
            Instant createdFrom,
            Instant createdTo,
            String cursor,
            Integer limitParam) {
        return listMerchantOrders(
                tenantId, status, paymentMethod, searchDisplayNumber, createdFrom, createdTo, null, cursor, limitParam);
    }

    public OrderSummaryPage listMerchantOrders(
            UUID tenantId,
            OrderStatus status,
            OrderPaymentMethod paymentMethod,
            String searchDisplayNumber,
            Instant createdFrom,
            Instant createdTo,
            UUID customerId,
            String cursor,
            Integer limitParam) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        int limit = resolveLimit(limitParam);
        MerchantOrderFilter filter =
                new MerchantOrderFilter(status, paymentMethod, searchDisplayNumber, createdFrom, createdTo, customerId);
        String fingerprint = buildFilterFingerprint(filter);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            DecodedCursor decoded = cursorCodec.decodeAndVerifyCursor(cursor, tenantId, CURSOR_SCOPE, fingerprint);
            List<Order> fetched = orderRepository.listMerchantOrders(tenantId, filter, decoded, limit + 1);
            boolean hasMore = fetched.size() > limit;
            List<Order> pageItems = hasMore ? fetched.subList(0, limit) : fetched;
            String nextCursor = null;
            if (hasMore && !pageItems.isEmpty()) {
                Order last = pageItems.get(pageItems.size() - 1);
                nextCursor = cursorCodec.encodeCursor(tenantId, CURSOR_SCOPE, fingerprint, last.createdAt(), last.id());
            }
            return new OrderSummaryPage(List.copyOf(pageItems), nextCursor, hasMore);
        });
    }

    private static int resolveLimit(Integer limitParam) {
        if (limitParam == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (limitParam < 1 || limitParam > MAX_PAGE_SIZE) {
            throw CommerceOsException.validationFailed(
                    "Invalid pagination limit.",
                    List.of(new com.commerceos.shared.error.FieldViolation(
                            "/limit", "limit must be between 1 and " + MAX_PAGE_SIZE, "OUT_OF_RANGE")));
        }
        return limitParam;
    }

    private static String buildFilterFingerprint(MerchantOrderFilter filter) {
        return String.join(
                ";",
                filter.status() == null ? "" : filter.status().name(),
                filter.paymentMethod() == null ? "" : filter.paymentMethod().name(),
                filter.searchDisplayNumberPrefix() == null
                        ? ""
                        : filter.searchDisplayNumberPrefix().trim(),
                filter.createdFrom() == null ? "" : filter.createdFrom().toString(),
                filter.createdTo() == null ? "" : filter.createdTo().toString(),
                filter.customerId() == null ? "" : filter.customerId().toString());
    }
}
