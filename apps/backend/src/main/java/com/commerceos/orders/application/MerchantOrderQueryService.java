package com.commerceos.orders.application;

import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderAddonView;
import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderAddressView;
import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderContactView;
import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderDetailResponse;
import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderHistoryView;
import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderLineView;
import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderPageResponse;
import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderPolicyView;
import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderSummaryView;
import com.commerceos.orders.application.OrderReadService.OrderDetailProjection;
import com.commerceos.orders.application.OrderReadService.OrderSummaryPage;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * RBAC-enforced merchant order list and detail query facade delegating tenant-scoped
 * reads to {@link OrderReadService} without N+1 queries or secret hash leakage.
 */
@Service
public class MerchantOrderQueryService {

    private static final int MAX_PREFIX_QUERY_LENGTH = 40;
    private static final Pattern SAFE_ORDER_PREFIX = Pattern.compile("^[A-Za-z0-9-]+$");
    private static final Set<WorkspacePermission> ORDER_READ_PERMISSIONS =
            Set.of(WorkspacePermission.ORDER_VIEW, WorkspacePermission.ORDER_FULFILMENT_VIEW);

    private final MerchantAuthorizationGuard authorizationGuard;
    private final OrderReadService orderReadService;
    private final ObjectMapper objectMapper;

    public MerchantOrderQueryService(
            MerchantAuthorizationGuard authorizationGuard,
            OrderReadService orderReadService,
            ObjectMapper objectMapper) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.orderReadService = Objects.requireNonNull(orderReadService, "orderReadService must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public MerchantOrderPageResponse listOrders(
            AuthenticatedActor actor,
            UUID tenantId,
            OrderStatus status,
            OrderPaymentMethod paymentMethod,
            String searchQuery,
            Instant createdFrom,
            Instant createdTo,
            String cursor,
            Integer limit) {
        return listOrders(
                actor, tenantId, status, paymentMethod, searchQuery, createdFrom, createdTo, null, cursor, limit);
    }

    public MerchantOrderPageResponse listOrders(
            AuthenticatedActor actor,
            UUID tenantId,
            OrderStatus status,
            OrderPaymentMethod paymentMethod,
            String searchQuery,
            Instant createdFrom,
            Instant createdTo,
            UUID customerId,
            String cursor,
            Integer limit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requireAnyPermission(actor, tenantId, ORDER_READ_PERMISSIONS);
        if (customerId != null) {
            authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
            authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CUSTOMER_VIEW);
        }

        String normalizedQuery = normalizeAndValidatePrefix(searchQuery);
        validateDateRange(createdFrom, createdTo);

        OrderSummaryPage page = orderReadService.listMerchantOrders(
                tenantId, status, paymentMethod, normalizedQuery, createdFrom, createdTo, customerId, cursor, limit);
        List<MerchantOrderSummaryView> views = page.items().stream()
                .map(MerchantOrderQueryService::toSummaryView)
                .toList();
        return new MerchantOrderPageResponse(views, page.nextCursor(), page.hasMore());
    }

    public MerchantOrderDetailResponse getOrderDetail(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        authorizationGuard.requireAnyPermission(actor, tenantId, ORDER_READ_PERMISSIONS);

        OrderDetailProjection detail = orderReadService.getOrderDetail(tenantId, orderId);
        return toDetailResponse(detail);
    }

    private static String normalizeAndValidatePrefix(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return null;
        }
        String trimmed = rawQuery.trim();
        List<FieldViolation> violations = new ArrayList<>();
        if (trimmed.length() > MAX_PREFIX_QUERY_LENGTH
                || !SAFE_ORDER_PREFIX.matcher(trimmed).matches()) {
            violations.add(new FieldViolation(
                    "/q",
                    "Order number search prefix may contain up to 40 alphanumeric or '-' characters.",
                    "INVALID_FORMAT"));
            throw CommerceOsException.validationFailed("Invalid order search query parameter.", violations);
        }
        return trimmed;
    }

    private static void validateDateRange(Instant from, Instant to) {
        if (from != null && to != null && from.isAfter(to)) {
            throw CommerceOsException.validationFailed(
                    "Invalid order date filter range.",
                    List.of(new FieldViolation("/from", "'from' cannot be after 'to'.", "INVALID_RANGE")));
        }
    }

    private static MerchantOrderSummaryView toSummaryView(Order o) {
        return new MerchantOrderSummaryView(
                o.id(),
                o.displayNumber().value(),
                o.status(),
                o.paymentMethod(),
                o.ownershipType(),
                o.customerId(),
                o.historicalCustomerExcluded(),
                o.currency(),
                o.subtotalPaise(),
                o.discountPaise(),
                o.shippingPaise(),
                o.shippingDiscountPaise(),
                o.taxablePaise(),
                o.taxPaise(),
                o.grandTotalPaise(),
                o.exceptionFlag(),
                o.reservationExpiresAt(),
                o.createdAt(),
                o.updatedAt());
    }

    private MerchantOrderDetailResponse toDetailResponse(OrderDetailProjection detail) {
        Order o = detail.order();
        MerchantOrderContactView contact = parseContact(o.contactSnapshotJson());
        MerchantOrderAddressView address = parseAddress(o.addressSnapshotJson());
        MerchantOrderPolicyView policy = parsePolicy(o.policySnapshotJson());
        List<MerchantOrderLineView> lines = detail.items().stream()
                .map(item -> toLineView(item, detail.addonsByItemId().getOrDefault(item.id(), List.of())))
                .toList();
        List<MerchantOrderHistoryView> history = detail.history().stream()
                .map(h -> new MerchantOrderHistoryView(
                        h.id(),
                        h.priorStatus(),
                        h.newStatus(),
                        h.actor(),
                        h.actorType(),
                        h.reason(),
                        h.occurredAt(),
                        h.correlationId()))
                .toList();
        return new MerchantOrderDetailResponse(
                o.id(),
                o.displayNumber().value(),
                o.status(),
                o.paymentMethod(),
                o.ownershipType(),
                o.customerId(),
                o.quoteId(),
                o.couponId(),
                o.stockReservationGroupId(),
                o.couponRedemptionId(),
                o.historicalCustomerExcluded(),
                o.testOrder(),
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
                contact,
                address,
                policy,
                lines,
                history,
                o.reservationExpiresAt(),
                o.confirmedAt(),
                o.expiredAt(),
                o.cancelledAt(),
                o.completedAt(),
                o.anonymizedAt(),
                o.version(),
                o.createdAt(),
                o.updatedAt());
    }

    private static MerchantOrderLineView toLineView(OrderItem i, List<OrderItemAddon> addons) {
        List<MerchantOrderAddonView> addonViews = addons.stream()
                .map(a -> new MerchantOrderAddonView(
                        a.id(),
                        a.addonDefinitionId(),
                        a.addonCodeSnapshot(),
                        a.type(),
                        a.labelSnapshot(),
                        a.inputValue(),
                        a.quantity(),
                        a.pricePaise(),
                        a.taxPaise(),
                        a.componentVariantIdSnapshot(),
                        a.componentUnitsPerItem()))
                .toList();
        return new MerchantOrderLineView(
                i.id(),
                i.productId(),
                i.variantId(),
                i.cartLineId(),
                i.productSlugSnapshot(),
                i.skuSnapshot(),
                i.titleSnapshot(),
                i.optionSignatureSnapshot(),
                i.hsnCode(),
                i.taxClass(),
                i.taxRuleId(),
                i.taxRuleVersion(),
                i.gstRateBps(),
                i.codAllowedSnapshot(),
                i.orderedQty(),
                i.allocatedQty(),
                i.cancelledQty(),
                i.shippedQty(),
                i.deliveredQty(),
                i.returnedQty(),
                i.replacementQty(),
                i.refundedQty(),
                i.unitPricePaise(),
                i.addonUnitTotalPaise(),
                i.configuredUnitPricePaise(),
                i.addonTotalPaise(),
                i.lineSubtotalPaise(),
                i.discountPaise(),
                i.taxablePaise(),
                i.cgstPaise(),
                i.sgstPaise(),
                i.utgstPaise(),
                i.igstPaise(),
                i.shippingPaise(),
                i.lineTotalPaise(),
                addonViews);
    }

    private MerchantOrderContactView parseContact(String json) {
        JsonNode node = readTreeSafe(json);
        return new MerchantOrderContactView(
                textOrNull(node, "recipientName"),
                textOrNull(node, "email"),
                textOrNull(node, "phone"),
                textOrNull(node, "ownershipType"));
    }

    private MerchantOrderAddressView parseAddress(String json) {
        JsonNode node = readTreeSafe(json);
        return new MerchantOrderAddressView(
                uuidOrNull(node, "addressId"),
                longOrNull(node, "addressVersion"),
                textOrNull(node, "recipientName"),
                textOrNull(node, "phone"),
                textOrNull(node, "line1"),
                textOrNull(node, "line2"),
                textOrNull(node, "city"),
                textOrNull(node, "stateCode"),
                textOrNull(node, "postalCode"),
                textOrNull(node, "country"));
    }

    private MerchantOrderPolicyView parsePolicy(String json) {
        JsonNode node = readTreeSafe(json);
        return new MerchantOrderPolicyView(
                node.path("snapshotFormatVersion").asInt(1),
                uuidOrNull(node, "originLocationId"),
                longOrNull(node, "originVersion"),
                textOrNull(node, "originStateCode"),
                uuidOrNull(node, "shippingZoneId"),
                longOrNull(node, "shippingZoneVersion"),
                textOrNull(node, "shippingMethod"),
                longOrNull(node, "taxPolicyVersion"),
                textOrNull(node, "supplyType"),
                textOrNull(node, "stateComponentType"),
                boolOrNull(node, "taxInclusivePricing"),
                textOrNull(node, "gstRegistrationType"),
                uuidOrNull(node, "couponId"),
                textOrNull(node, "couponCode"));
    }

    private JsonNode readTreeSafe(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Corrupt immutable order snapshot JSON", ex);
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull()) ? null : child.asString();
    }

    private static Long longOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull()) ? null : child.asLong();
    }

    private static Boolean boolOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull()) ? null : child.asBoolean();
    }

    private static UUID uuidOrNull(JsonNode node, String field) {
        String raw = textOrNull(node, field);
        return raw == null || raw.isBlank() ? null : UUID.fromString(raw);
    }
}
