package com.commerceos.fulfilment.api.web;

import com.commerceos.fulfilment.application.ShopperShipmentDtos.ShopperShipmentItemView;
import com.commerceos.fulfilment.application.ShopperShipmentDtos.ShopperShipmentResponse;
import com.commerceos.fulfilment.application.ShopperShipmentDtos.ShopperTrackingEventView;
import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShipmentItem;
import com.commerceos.fulfilment.internal.persistence.ShipmentJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingTrackingEventJdbcRepository;
import com.commerceos.orders.application.OrderFulfilmentPort;
import com.commerceos.orders.application.OrderFulfilmentPort.InvoiceSummary;
import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Shopper and verified-guest read-only endpoints for order shipments and tracking timelines. */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Shopper Shipments", description = "Customer-owned shipment status and tracking timelines")
public class AccountOrderShipmentController {

    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final OrderFulfilmentPort orderFulfilmentPort;
    private final ShipmentJdbcRepository shipmentRepository;
    private final ShippingTrackingEventJdbcRepository trackingRepository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public AccountOrderShipmentController(
            OrderPaymentAccessPort orderPaymentAccessPort,
            OrderFulfilmentPort orderFulfilmentPort,
            ShipmentJdbcRepository shipmentRepository,
            ShippingTrackingEventJdbcRepository trackingRepository,
            TenantTransactionExecutor tenantTxExecutor) {
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.orderFulfilmentPort = Objects.requireNonNull(orderFulfilmentPort, "orderFulfilmentPort must not be null");
        this.shipmentRepository = Objects.requireNonNull(shipmentRepository, "shipmentRepository must not be null");
        this.trackingRepository = Objects.requireNonNull(trackingRepository, "trackingRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    @GetMapping("/api/v1/account/orders/{orderId}/shipments")
    @Operation(summary = "List shipments and tracking events for an authenticated shopper order")
    public ResponseEntity<List<ShopperShipmentResponse>> listShopperShipments(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(loadAuthorizedShipments(actor, tenantId, orderId, servletRequest));
    }

    @GetMapping("/api/v1/track/orders/{orderId}/shipments")
    @Operation(summary = "List shipments and tracking events for a verified guest order cookie")
    public ResponseEntity<List<ShopperShipmentResponse>> listTrackedGuestShipments(
            @PathVariable UUID orderId, HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(loadAuthorizedShipments(null, tenantId, orderId, servletRequest));
    }

    private List<ShopperShipmentResponse> loadAuthorizedShipments(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, HttpServletRequest servletRequest) {
        orderPaymentAccessPort.authorizeOrderRead(
                actor, tenantId, orderId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<Shipment> shipments = shipmentRepository.findByOrderId(tenantId, orderId);
            if (shipments.isEmpty()) {
                return List.of();
            }
            Map<UUID, List<ShipmentItem>> itemsByShipment =
                    shipmentRepository.findItemsByOrderId(tenantId, orderId).stream()
                            .collect(Collectors.groupingBy(ShipmentItem::shipmentId));
            return shipments.stream()
                    .map(s -> {
                        Optional<InvoiceSummary> inv =
                                orderFulfilmentPort.findInvoiceSummaryByShipmentId(tenantId, s.id());
                        List<ShopperShipmentItemView> itemViews =
                                itemsByShipment.getOrDefault(s.id(), List.of()).stream()
                                        .map(i -> new ShopperShipmentItemView(i.orderItemId(), i.quantity()))
                                        .toList();
                        List<ShopperTrackingEventView> events =
                                trackingRepository.findByShipmentId(tenantId, s.id()).stream()
                                        .map(e -> new ShopperTrackingEventView(
                                                e.mappedState(), e.activitySummary(), e.occurredAt()))
                                        .toList();
                        return new ShopperShipmentResponse(
                                s.id(),
                                s.orderId(),
                                s.state(),
                                s.provider(),
                                s.carrier(),
                                s.trackingNumber(),
                                sanitizeExternalTrackingUrl(s.trackingUrl()),
                                s.packedAt(),
                                s.shippedAt(),
                                s.deliveredAt(),
                                inv.map(InvoiceSummary::invoiceId).orElse(null),
                                inv.map(InvoiceSummary::invoiceNumber).orElse(null),
                                itemViews,
                                events);
                    })
                    .toList();
        });
    }

    private static String sanitizeExternalTrackingUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                return null;
            }
            return uri.toString();
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
