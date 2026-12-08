package com.commerceos.payments.api.web;

import com.commerceos.payments.application.MerchantPaymentFinancialQueryService;
import com.commerceos.payments.application.MerchantPaymentFinancialQueryService.MerchantRefundListResponse;
import com.commerceos.payments.application.MerchantPaymentFinancialQueryService.OrderPaymentSummaryResponse;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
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
 * RBAC-enforced merchant REST endpoints providing sanitized financial exception and refund status
 * visibility under {@code /api/v1/merchant}.
 */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Financial Exceptions", description = "Sanitized order payment and refund exception visibility")
public class MerchantPaymentFinancialController {

    private final MerchantPaymentFinancialQueryService queryService;

    public MerchantPaymentFinancialController(MerchantPaymentFinancialQueryService queryService) {
        this.queryService = Objects.requireNonNull(queryService, "queryService must not be null");
    }

    @GetMapping("/payments/orders/{orderId}")
    @Operation(summary = "Retrieve sanitized payment capture and automatic exception refund status for an order")
    public ResponseEntity<OrderPaymentSummaryResponse> getOrderPaymentSummary(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID orderId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        OrderPaymentSummaryResponse summary = queryService.getOrderPaymentSummary(actor, activeTenantId, orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(summary);
    }

    @GetMapping("/refunds")
    @Operation(summary = "List tenant exception, pending, and unresolved refund records")
    public ResponseEntity<MerchantRefundListResponse> listRefunds(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantRefundListResponse list = queryService.listRefundsAndExceptions(actor, activeTenantId, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(list);
    }
}
