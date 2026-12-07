package com.commerceos.checkout.api.web;

import com.commerceos.checkout.application.CheckoutOrderDtos.OrderPlacementResponse;
import com.commerceos.checkout.application.CheckoutOrderDtos.PlaceOrderRequest;
import com.commerceos.checkout.application.CheckoutOrderService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Storefront REST controller for atomic checkout order placement and shopper/guest order status
 * lookup backed by durable PostgreSQL idempotency and multi-order opaque guest cookies.
 */
@RestController
@RequestMapping("/api/v1/checkout/orders")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Checkout Orders", description = "Atomic storefront order placement and shopper order status")
public class CheckoutOrderController {

    private final CheckoutOrderService checkoutOrderService;

    public CheckoutOrderController(CheckoutOrderService checkoutOrderService) {
        this.checkoutOrderService =
                Objects.requireNonNull(checkoutOrderService, "checkoutOrderService must not be null");
    }

    @PostMapping
    @Operation(summary = "Atomically validate a checkout quote and create a pending prepaid order")
    public ResponseEntity<OrderPlacementResponse> placeOrder(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @Valid @RequestBody PlaceOrderRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        OrderPlacementResponse response = checkoutOrderService.placeOrderHttp(
                actor, tenantId, request, httpRequest, httpResponse, idempotencyKey);
        return ResponseEntity.created(URI.create("/api/v1/checkout/orders/" + response.orderId() + "/status"))
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(response);
    }

    @GetMapping("/{orderId}/status")
    @Operation(summary = "Retrieve safe order placement status for the owning shopper or guest order cookie")
    public ResponseEntity<OrderPlacementResponse> getOrderStatus(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            HttpServletRequest httpRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        OrderPlacementResponse response =
                checkoutOrderService.getStorefrontOrderStatus(actor, tenantId, orderId, httpRequest);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(response);
    }
}
