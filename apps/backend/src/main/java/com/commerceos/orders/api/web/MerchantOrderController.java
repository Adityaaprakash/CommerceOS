package com.commerceos.orders.api.web;

import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderDetailResponse;
import com.commerceos.orders.application.MerchantOrderDtos.MerchantOrderPageResponse;
import com.commerceos.orders.application.MerchantOrderQueryService;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * RBAC-enforced merchant REST endpoints for tenant-scoped order directory browsing and
 * immutable order detail inspection under {@code /api/v1/merchant/orders}.
 */
@RestController
@RequestMapping("/api/v1/merchant/orders")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Orders", description = "Tenant-scoped order listing and immutable order snapshot views")
public class MerchantOrderController {

    private final MerchantOrderQueryService orderQueryService;

    public MerchantOrderController(MerchantOrderQueryService orderQueryService) {
        this.orderQueryService = Objects.requireNonNull(orderQueryService, "orderQueryService must not be null");
    }

    @GetMapping
    @Operation(summary = "List tenant orders with cursor pagination and status/payment/date/prefix/customer filters")
    public ResponseEntity<MerchantOrderPageResponse> listOrders(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "status", required = false) OrderStatus status,
            @RequestParam(value = "paymentMethod", required = false) OrderPaymentMethod paymentMethod,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "from", required = false) Instant from,
            @RequestParam(value = "to", required = false) Instant to,
            @RequestParam(value = "customerId", required = false) UUID customerId,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantOrderPageResponse page = orderQueryService.listOrders(
                actor, activeTenantId, status, paymentMethod, query, from, to, customerId, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    @GetMapping("/{orderId}")
    @Operation(summary = "Retrieve immutable commercial order detail, line items, add-ons, and status history")
    public ResponseEntity<MerchantOrderDetailResponse> getOrderDetail(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID orderId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantOrderDetailResponse response = orderQueryService.getOrderDetail(actor, activeTenantId, orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
