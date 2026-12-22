package com.commerceos.orders.api.web;

import com.commerceos.orders.application.OrderCancellationDtos.CancellationResponse;
import com.commerceos.orders.application.OrderCancellationDtos.CreateCancellationRequest;
import com.commerceos.orders.application.OrderCancellationService;
import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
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

/** Shopper and verified-guest entry point for pre-dispatch cancellation requests. */
@RestController
@RequestMapping("/api/v1/account/orders")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Shopper Order Cancellations", description = "Customer-owned order cancellation requests")
public class AccountOrderCancellationController {
    private final OrderCancellationService cancellationService;
    private final OrderPaymentAccessPort orderPaymentAccessPort;

    public AccountOrderCancellationController(
            OrderCancellationService cancellationService, OrderPaymentAccessPort orderPaymentAccessPort) {
        this.cancellationService = Objects.requireNonNull(cancellationService, "cancellationService must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
    }

    @PostMapping("/{orderId}/cancellation-requests")
    @Operation(
            summary = "Request cancellation; applies eligible pre-pack scope or queues merchant review after packing")
    public ResponseEntity<CancellationResponse> requestCancellation(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateCancellationRequest request,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CancellationResponse response = cancellationService.requestShopperCancellation(
                actor,
                tenantId,
                orderId,
                orderPaymentAccessPort.readGuestOrderTokens(servletRequest),
                idempotencyKey,
                request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/{orderId}/cancellation-requests")
    @Operation(summary = "List cancellation requests submitted for an owned order")
    public ResponseEntity<List<CancellationResponse>> listCancellations(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(cancellationService.listForShopperOrder(
                        actor, tenantId, orderId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest)));
    }
}
