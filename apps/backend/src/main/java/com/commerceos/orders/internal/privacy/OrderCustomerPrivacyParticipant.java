package com.commerceos.orders.internal.privacy;

import com.commerceos.customers.application.CustomerPrivacyParticipant;
import com.commerceos.customers.domain.CustomerPrivacyPolicy;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Propagates DPDP customer data export and anonymization across {@code public.orders},
 * {@code public.order_items}, and {@code public.order_item_addons}: scrubs customer contact,
 * shipping address, guest access tokens, {@code customer_id}, and {@code TEXT}/{@code NUMBER}
 * personal add-on inputs while strictly preserving immutable financial accounting, tax totals,
 * and {@code OPTION_COMPONENT} references.
 */
@Component
@org.springframework.core.annotation.Order(5)
public class OrderCustomerPrivacyParticipant implements CustomerPrivacyParticipant {

    public static final String EXPORT_MODULE = "orders";
    private static final String ERASED_PLACEHOLDER = "[ERASED]";

    private final OrderJdbcRepository orderRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ObjectMapper objectMapper;

    public OrderCustomerPrivacyParticipant(
            OrderJdbcRepository orderRepository,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectMapper objectMapper) {
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    public String participantName() {
        return EXPORT_MODULE;
    }

    @Override
    public PropagationOutcome onCustomerAnonymized(
            UUID tenantId, UUID customerId, UUID shopperIdentityId, Instant occurredAt) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        Instant effectiveTime = occurredAt != null ? occurredAt : orderRepository.dbClockNow(tenantId);
        // Lock order: customers (held FOR UPDATE by PrivacyRequestService) -> orders (id ASC FOR UPDATE)
        List<Order> lockedOrders = orderRepository.lockByCustomerForPrivacyErasure(tenantId, customerId);
        String erasedContactJson = buildErasedContactJson();
        String erasedAddressJson = buildErasedAddressJson();

        int anonymizedOrders = 0;
        int anonymizedAddons = 0;
        for (Order order : lockedOrders) {
            anonymizedOrders += orderRepository.anonymizeOrderPii(
                    tenantId, order.id(), erasedContactJson, erasedAddressJson, effectiveTime);
            anonymizedAddons += orderRepository.anonymizePersonalAddonsForOrder(tenantId, order.id());
        }

        String detail = "anonymizedOrders=" + anonymizedOrders + ",anonymizedPersonalAddons=" + anonymizedAddons;
        return new PropagationOutcome(EXPORT_MODULE, PropagationStatus.COMPLETED, detail);
    }

    @Override
    public Optional<PrivacyParticipantExportSection> exportCustomerData(UUID tenantId, UUID customerId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        List<Order> orders = orderRepository.findByCustomerForPrivacyExport(tenantId, customerId);
        if (orders.isEmpty()) {
            return Optional.of(new PrivacyParticipantExportSection(EXPORT_MODULE, List.of()));
        }

        List<UUID> orderIds = orders.stream().map(Order::id).toList();
        Map<UUID, List<OrderItem>> itemsByOrderId = orderRepository.findItemsByOrderIds(tenantId, orderIds).stream()
                .collect(Collectors.groupingBy(OrderItem::orderId));
        Map<UUID, List<OrderItemAddon>> addonsByItemId =
                orderRepository.findAddonsByOrderIds(tenantId, orderIds).stream()
                        .collect(Collectors.groupingBy(OrderItemAddon::orderItemId));

        List<Map<String, Object>> exported = new ArrayList<>(orders.size());
        for (Order order : orders) {
            exported.add(toExportRecord(order, itemsByOrderId.getOrDefault(order.id(), List.of()), addonsByItemId));
        }
        return Optional.of(new PrivacyParticipantExportSection(EXPORT_MODULE, exported));
    }

    private Map<String, Object> toExportRecord(
            Order order, List<OrderItem> items, Map<UUID, List<OrderItemAddon>> addonsByItemId) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("orderId", order.id().toString());
        record.put("orderNumber", order.displayNumber().value());
        record.put("status", order.status().name());
        record.put("paymentMethod", order.paymentMethod().name());
        record.put("currency", order.currency());
        record.put("subtotalPaise", order.subtotalPaise());
        record.put("discountPaise", order.discountPaise());
        record.put("shippingPaise", order.shippingPaise());
        record.put("shippingDiscountPaise", order.shippingDiscountPaise());
        record.put("taxablePaise", order.taxablePaise());
        record.put("taxPaise", order.taxPaise());
        record.put("grandTotalPaise", order.grandTotalPaise());
        record.put("contact", parseJsonSafe(order.contactSnapshotJson()));
        record.put("shippingAddress", parseJsonSafe(order.addressSnapshotJson()));
        record.put("createdAt", order.createdAt().toString());
        record.put(
                "items",
                items.stream().map(i -> toItemExport(i, addonsByItemId)).toList());
        return record;
    }

    private static Map<String, Object> toItemExport(OrderItem item, Map<UUID, List<OrderItemAddon>> addonsByItemId) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("sku", item.skuSnapshot());
        line.put("title", item.titleSnapshot());
        line.put("quantity", item.orderedQty());
        line.put("lineTotalPaise", item.lineTotalPaise());
        List<Map<String, Object>> addons = addonsByItemId.getOrDefault(item.id(), List.of()).stream()
                .map(a -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("addonCode", a.addonCodeSnapshot());
                    m.put("type", a.type().name());
                    m.put("label", a.labelSnapshot());
                    m.put("inputValue", a.inputValue());
                    m.put("pricePaise", a.pricePaise());
                    return m;
                })
                .toList();
        line.put("addons", addons);
        return line;
    }

    private Object parseJsonSafe(String json) {
        try {
            JsonNode tree = objectMapper.readTree(json);
            return objectMapper.treeToValue(tree, Map.class);
        } catch (RuntimeException ex) {
            return Map.of();
        }
    }

    private String buildErasedContactJson() {
        Map<String, Object> contact = new LinkedHashMap<>();
        contact.put("recipientName", CustomerPrivacyPolicy.ANONYMIZED_DISPLAY_NAME);
        contact.put("email", null);
        contact.put("phone", null);
        contact.put("ownershipType", "ERASED");
        return writeJson(contact);
    }

    private String buildErasedAddressJson() {
        Map<String, Object> addr = new LinkedHashMap<>();
        addr.put("recipientName", CustomerPrivacyPolicy.ANONYMIZED_DISPLAY_NAME);
        addr.put("phone", null);
        addr.put("line1", ERASED_PLACEHOLDER);
        addr.put("line2", null);
        addr.put("city", ERASED_PLACEHOLDER);
        addr.put("stateCode", null);
        addr.put("postalCode", null);
        addr.put("country", "IN");
        return writeJson(addr);
    }

    private String writeJson(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed serializing erased order PII snapshot", ex);
        }
    }
}
