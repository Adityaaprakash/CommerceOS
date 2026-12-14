package com.commerceos.orders.api.web;

import com.commerceos.orders.application.OrderExchangeDtos.CreateExchangeRequest;
import com.commerceos.orders.application.OrderExchangeDtos.ExchangeResponse;
import com.commerceos.orders.application.OrderExchangeService;
import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.orders.application.OrderReturnDtos.CreateReturnRequest;
import com.commerceos.orders.application.OrderReturnDtos.InitiateReturnEvidenceRequest;
import com.commerceos.orders.application.OrderReturnDtos.ReturnEvidenceDownloadResponse;
import com.commerceos.orders.application.OrderReturnDtos.ReturnEvidenceUploadResponse;
import com.commerceos.orders.application.OrderReturnDtos.ReturnResponse;
import com.commerceos.orders.application.OrderReturnService;
import com.commerceos.orders.application.ReturnEvidenceService;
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

/** Shopper and verified-guest entry point for return requests and unreviewed withdrawal. */
@RestController
@RequestMapping("/api/v1/account/returns")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Shopper Returns", description = "Customer-owned post-delivery return requests")
public class AccountReturnController {
    private final OrderReturnService returnService;
    private final OrderExchangeService exchangeService;
    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final ReturnEvidenceService returnEvidenceService;

    public AccountReturnController(
            OrderReturnService returnService,
            OrderExchangeService exchangeService,
            OrderPaymentAccessPort orderPaymentAccessPort,
            ReturnEvidenceService returnEvidenceService) {
        this.returnService = Objects.requireNonNull(returnService, "returnService must not be null");
        this.exchangeService = Objects.requireNonNull(exchangeService, "exchangeService must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.returnEvidenceService =
                Objects.requireNonNull(returnEvidenceService, "returnEvidenceService must not be null");
    }

    @PostMapping("/orders/{orderId}")
    @Operation(summary = "Request a post-delivery return within the policy window")
    public ResponseEntity<ReturnResponse> request(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateReturnRequest request,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        ReturnResponse response = returnService.requestShopperReturn(
                actor,
                tenantId,
                orderId,
                orderPaymentAccessPort.readGuestOrderTokens(servletRequest),
                idempotencyKey,
                request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/orders/{orderId}")
    @Operation(summary = "List return requests for an owned order")
    public ResponseEntity<List<ReturnResponse>> list(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(returnService.listForOrder(
                        actor, tenantId, orderId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest)));
    }

    @PostMapping("/{requestId}/cancel")
    @Operation(summary = "Withdraw an unreviewed return request")
    public ResponseEntity<ReturnResponse> withdraw(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID requestId,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(returnService.withdrawShopperReturn(
                        actor, tenantId, requestId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest)));
    }

    @PostMapping("/{requestId}/evidence/uploads")
    @Operation(summary = "Initiate a private, server-authorized return-evidence upload")
    public ResponseEntity<ReturnEvidenceUploadResponse> initiateEvidence(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID requestId,
            @Valid @RequestBody InitiateReturnEvidenceRequest request,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        ReturnEvidenceService.Upload upload = returnEvidenceService.initiate(
                actor,
                tenantId,
                requestId,
                orderPaymentAccessPort.readGuestOrderTokens(servletRequest),
                request.contentType(),
                request.sizeBytes());
        var authorization = upload.authorization();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new ReturnEvidenceUploadResponse(
                        upload.evidenceId(),
                        authorization.method(),
                        authorization.url(),
                        authorization.formFields(),
                        authorization.requiredHeaders(),
                        authorization.maxBytes(),
                        authorization.expiresAt()));
    }

    @PostMapping("/evidence/{evidenceId}/complete")
    @Operation(summary = "Validate and malware-scan uploaded return evidence")
    public ResponseEntity<Void> completeEvidence(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID evidenceId,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        returnEvidenceService.complete(
                actor, tenantId, evidenceId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/evidence/{evidenceId}/download")
    @Operation(summary = "Issue a short-lived signed URL for approved owned return evidence")
    public ResponseEntity<ReturnEvidenceDownloadResponse> downloadEvidence(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID evidenceId,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        var url = returnEvidenceService.download(
                actor, tenantId, evidenceId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new ReturnEvidenceDownloadResponse(url.url(), url.expiresAt()));
    }

    @PostMapping("/{requestId}/exchange")
    @Operation(summary = "Create an equal-price exchange and zero-total replacement order from an inspected return")
    public ResponseEntity<ExchangeResponse> createExchange(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateExchangeRequest request,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(exchangeService.createShopperExchange(
                        actor,
                        tenantId,
                        requestId,
                        orderPaymentAccessPort.readGuestOrderTokens(servletRequest),
                        idempotencyKey,
                        request));
    }

    @GetMapping("/orders/{orderId}/exchanges")
    @Operation(summary = "List exchanges created for an owned order")
    public ResponseEntity<List<ExchangeResponse>> listExchanges(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(exchangeService.listForOrder(
                        actor, tenantId, orderId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest)));
    }
}
