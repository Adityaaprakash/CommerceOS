package com.commerceos.orders.api.web;

import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderDetailResponse;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderPageResponse;
import com.commerceos.orders.application.ShopperOrderQueryService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated shopper order history and immutable order detail endpoints. */
@RestController
@RequestMapping("/api/v1/account/orders")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Shopper Orders", description = "Customer-owned order history and immutable detail views")
public class AccountOrderController {

    private final ShopperOrderQueryService orderQueryService;
    private final OrderPaymentAccessPort orderPaymentAccessPort;

    public AccountOrderController(
            ShopperOrderQueryService orderQueryService, OrderPaymentAccessPort orderPaymentAccessPort) {
        this.orderQueryService = Objects.requireNonNull(orderQueryService, "orderQueryService must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
    }

    @GetMapping
    @Operation(summary = "List orders owned by the authenticated shopper with keyset pagination")
    public ResponseEntity<ShopperOrderPageResponse> listOrders(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(orderQueryService.listShopperOrders(actor, tenantId, cursor, limit));
    }

    @GetMapping("/{orderId}")
    @Operation(summary = "Retrieve immutable order snapshot details for an owned shopper order")
    public ResponseEntity<ShopperOrderDetailResponse> getOrderDetail(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(orderQueryService.getAuthorizedOrderDetail(
                        actor, tenantId, orderId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest)));
    }
}
