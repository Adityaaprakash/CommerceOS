package com.commerceos.payments.api.web;

import com.commerceos.orders.application.OrderCreditNoteDtos.RefundCreditNoteReconciliationResponse;
import com.commerceos.payments.application.MerchantRefundDtos.InitiateOrderRefundRequest;
import com.commerceos.payments.application.MerchantRefundDtos.MerchantRefundDetailResponse;
import com.commerceos.payments.application.MerchantRefundDtos.OrderRefundSummaryResponse;
import com.commerceos.payments.application.MerchantRefundService;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant REST endpoints for initiating online Razorpay and offline COD refunds, executing
 * pending gateway recovery obligations, and querying order refund capacities and history.
 */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Refunds", description = "Online and offline merchant refund orchestration and capacity APIs")
public class MerchantRefundController {

    private final MerchantRefundService refundService;

    public MerchantRefundController(MerchantRefundService refundService) {
        this.refundService = Objects.requireNonNull(refundService, "refundService must not be null");
    }

    @PostMapping("/orders/{orderId}/refunds")
    @Operation(summary = "Initiate an idempotent online gateway or offline COD refund for an order")
    public ResponseEntity<MerchantRefundDetailResponse> initiateOrderRefund(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @PathVariable UUID orderId,
            @RequestBody InitiateOrderRefundRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantRefundDetailResponse response =
                refundService.initiateOrderRefund(actor, activeTenantId, orderId, idempotencyKey, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/refunds/{refundId}/execute")
    @Operation(summary = "Execute an existing REQUESTED gateway refund obligation against the provider")
    public ResponseEntity<MerchantRefundDetailResponse> executePendingGatewayRefund(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID refundId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantRefundDetailResponse response =
                refundService.executePendingGatewayRefund(actor, activeTenantId, refundId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/orders/{orderId}/refunds")
    @Operation(summary = "Inspect refundable balances, line capacities, and refund records for an order")
    public ResponseEntity<OrderRefundSummaryResponse> getOrderRefundSummary(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID orderId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        OrderRefundSummaryResponse response = refundService.getOrderRefundSummary(actor, activeTenantId, orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/refunds/{refundId}")
    @Operation(summary = "Retrieve detailed sanitized state and line breakdown for a single refund")
    public ResponseEntity<MerchantRefundDetailResponse> getRefundDetail(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID refundId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantRefundDetailResponse response = refundService.getRefundDetail(actor, activeTenantId, refundId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/refunds/{refundId}/credit-notes")
    @Operation(summary = "Idempotently issue and reconcile GST credit notes for a SUCCEEDED refund")
    public ResponseEntity<RefundCreditNoteReconciliationResponse> reconcileRefundCreditNotes(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID refundId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        RefundCreditNoteReconciliationResponse response =
                refundService.reconcileRefundCreditNotes(actor, activeTenantId, refundId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
