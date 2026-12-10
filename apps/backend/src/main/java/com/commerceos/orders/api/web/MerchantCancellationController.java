package com.commerceos.orders.api.web;

import com.commerceos.orders.application.OrderCancellationDtos.CancellationResponse;
import com.commerceos.orders.application.OrderCancellationDtos.CreateCancellationRequest;
import com.commerceos.orders.application.OrderCancellationDtos.ReviewCancellationRequest;
import com.commerceos.orders.application.OrderCancellationService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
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

/** Merchant-authorized cancellation resolution endpoints. */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Cancellations", description = "Review and resolve tenant cancellation requests")
public class MerchantCancellationController {
    private final OrderCancellationService cancellationService;

    public MerchantCancellationController(OrderCancellationService cancellationService) {
        this.cancellationService = Objects.requireNonNull(cancellationService, "cancellationService must not be null");
    }

    @PostMapping("/orders/{orderId}/cancel")
    @Operation(summary = "Merchant-initiated pre-dispatch cancellation")
    public ResponseEntity<CancellationResponse> cancelOrder(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateCancellationRequest request) {
        CancellationResponse response = cancellationService.merchantCancel(
                actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), orderId, idempotencyKey, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/orders/{orderId}/cancellation-requests")
    @Operation(summary = "List cancellation requests for an order")
    public ResponseEntity<List<CancellationResponse>> list(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID orderId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(cancellationService.listForOrder(
                        actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), orderId));
    }

    @PostMapping("/cancellations/{requestId}/approve")
    @Operation(summary = "Approve and apply a pending cancellation request after revalidation")
    public ResponseEntity<CancellationResponse> approve(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody ReviewCancellationRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(cancellationService.approve(
                        actor,
                        TenantRequestHeaders.assertMatchingBoundTenant(tenantId),
                        requestId,
                        idempotencyKey,
                        request.reason()));
    }

    @PostMapping("/cancellations/{requestId}/reject")
    @Operation(summary = "Reject a pending cancellation request without inventory or financial side effects")
    public ResponseEntity<CancellationResponse> reject(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody ReviewCancellationRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(cancellationService.reject(
                        actor,
                        TenantRequestHeaders.assertMatchingBoundTenant(tenantId),
                        requestId,
                        idempotencyKey,
                        request.reason()));
    }
}
