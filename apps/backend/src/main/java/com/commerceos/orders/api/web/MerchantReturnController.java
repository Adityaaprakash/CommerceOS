package com.commerceos.orders.api.web;

import com.commerceos.orders.application.OrderExchangeDtos.CreateExchangeRequest;
import com.commerceos.orders.application.OrderExchangeDtos.ExchangeResponse;
import com.commerceos.orders.application.OrderExchangeService;
import com.commerceos.orders.application.OrderReturnDtos.InitiateReturnEvidenceRequest;
import com.commerceos.orders.application.OrderReturnDtos.InspectReturnRequest;
import com.commerceos.orders.application.OrderReturnDtos.ReceiveReturnRequest;
import com.commerceos.orders.application.OrderReturnDtos.ReturnEvidenceDownloadResponse;
import com.commerceos.orders.application.OrderReturnDtos.ReturnEvidenceUploadResponse;
import com.commerceos.orders.application.OrderReturnDtos.ReturnResponse;
import com.commerceos.orders.application.OrderReturnDtos.ReviewReturnRequest;
import com.commerceos.orders.application.OrderReturnService;
import com.commerceos.orders.application.ReturnEvidenceService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Merchant review, physical receipt and inspection operations for return requests. */
@RestController
@RequestMapping("/api/v1/merchant/returns")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Returns", description = "Review and inspect tenant return requests")
public class MerchantReturnController {
    private final OrderReturnService returnService;
    private final OrderExchangeService exchangeService;
    private final ReturnEvidenceService returnEvidenceService;

    public MerchantReturnController(
            OrderReturnService returnService,
            OrderExchangeService exchangeService,
            ReturnEvidenceService returnEvidenceService) {
        this.returnService = Objects.requireNonNull(returnService, "returnService must not be null");
        this.exchangeService = Objects.requireNonNull(exchangeService, "exchangeService must not be null");
        this.returnEvidenceService =
                Objects.requireNonNull(returnEvidenceService, "returnEvidenceService must not be null");
    }

    @GetMapping
    @Operation(summary = "List return requests in the current workspace, optionally filtered by orderId")
    public ResponseEntity<List<ReturnResponse>> list(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @RequestParam(value = "orderId", required = false) UUID orderId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(returnService.merchantList(
                        actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), orderId));
    }

    @GetMapping("/{requestId}")
    @Operation(summary = "Read a tenant return request")
    public ResponseEntity<ReturnResponse> get(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID requestId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(returnService.merchantGet(
                        actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), requestId));
    }

    @PostMapping("/{requestId}/approve")
    @Operation(summary = "Approve a return after current delivery and quantity revalidation")
    public ResponseEntity<ReturnResponse> approve(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID requestId,
            @Valid @RequestBody ReviewReturnRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(returnService.approve(
                        actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), requestId, request.reason()));
    }

    @PostMapping("/{requestId}/reject")
    @Operation(summary = "Reject a return without stock or financial side effects")
    public ResponseEntity<ReturnResponse> reject(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID requestId,
            @Valid @RequestBody ReviewReturnRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(returnService.reject(
                        actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), requestId, request.reason()));
    }

    @PostMapping("/{requestId}/receive")
    @Operation(summary = "Record physical receipt; this does not make stock sellable")
    public ResponseEntity<ReturnResponse> receive(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID requestId,
            @Valid @RequestBody ReceiveReturnRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(returnService.receive(
                        actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), requestId, request));
    }

    @PostMapping("/{requestId}/inspect")
    @Operation(summary = "Inspect receipt and record exactly one restock or quarantine stock movement")
    public ResponseEntity<ReturnResponse> inspect(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID requestId,
            @Valid @RequestBody InspectReturnRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(returnService.inspect(
                        actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), requestId, request));
    }

    @PostMapping("/{requestId}/evidence/uploads")
    @Operation(summary = "Initiate a private merchant return-evidence upload")
    public ResponseEntity<ReturnEvidenceUploadResponse> initiateEvidence(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID requestId,
            @Valid @RequestBody InitiateReturnEvidenceRequest request) {
        UUID boundTenant = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ReturnEvidenceService.Upload upload = returnEvidenceService.initiateMerchant(
                actor, boundTenant, requestId, request.contentType(), request.sizeBytes());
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
    @Operation(summary = "Validate and malware-scan merchant-uploaded return evidence")
    public ResponseEntity<Void> completeEvidence(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID evidenceId) {
        returnEvidenceService.completeMerchant(
                actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), evidenceId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/evidence/{evidenceId}/download")
    @Operation(summary = "Issue a short-lived signed URL for approved tenant return evidence")
    public ResponseEntity<ReturnEvidenceDownloadResponse> downloadEvidence(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID evidenceId) {
        var url = returnEvidenceService.downloadMerchant(
                actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), evidenceId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new ReturnEvidenceDownloadResponse(url.url(), url.expiresAt()));
    }

    @PostMapping("/{requestId}/exchange")
    @Operation(summary = "Execute an equal-price exchange for an inspected return item")
    public ResponseEntity<ExchangeResponse> createExchange(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateExchangeRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(exchangeService.createMerchantExchange(
                        actor,
                        TenantRequestHeaders.assertMatchingBoundTenant(tenantId),
                        requestId,
                        idempotencyKey,
                        request));
    }
}
