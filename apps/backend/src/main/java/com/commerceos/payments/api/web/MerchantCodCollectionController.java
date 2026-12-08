package com.commerceos.payments.api.web;

import com.commerceos.payments.application.MerchantCodCollectionService;
import com.commerceos.payments.application.MerchantCodDtos.MerchantCodCollectionPageResponse;
import com.commerceos.payments.application.MerchantCodDtos.MerchantCodCollectionView;
import com.commerceos.payments.application.MerchantCodDtos.ReconcileCodCollectionRequest;
import com.commerceos.payments.application.MerchantCodDtos.RecordCodCollectionRequest;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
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

/**
 * Step-up MFA and RBAC-enforced merchant REST endpoints for COD cash collection recording,
 * settlement reconciliation, and tenant-scoped COD ledger visibility.
 */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant COD Collections",
        description = "Tenant-scoped COD cash collection recording and remittance reconciliation")
public class MerchantCodCollectionController {

    private final MerchantCodCollectionService codCollectionService;

    public MerchantCodCollectionController(MerchantCodCollectionService codCollectionService) {
        this.codCollectionService =
                Objects.requireNonNull(codCollectionService, "codCollectionService must not be null");
    }

    @PostMapping("/orders/{orderId}/cod-collect")
    @Operation(summary = "Record exact customer cash collection for an eligible COD order (ORDER_VIEW + step-up MFA)")
    public ResponseEntity<MerchantCodCollectionView> recordCollection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @PathVariable UUID orderId,
            @Valid @RequestBody RecordCodCollectionRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantCodCollectionView view =
                codCollectionService.recordCollected(actor, activeTenantId, orderId, idempotencyKey, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view);
    }

    @PostMapping("/orders/{orderId}/cod-reconcile")
    @Operation(
            summary =
                    "Reconcile a COLLECTED COD obligation against bank settlement remittance (FINANCE_EXPORT + step-up MFA)")
    public ResponseEntity<MerchantCodCollectionView> reconcileSettlement(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @PathVariable UUID orderId,
            @Valid @RequestBody ReconcileCodCollectionRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantCodCollectionView view =
                codCollectionService.reconcile(actor, activeTenantId, orderId, idempotencyKey, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view);
    }

    @GetMapping("/orders/{orderId}/cod-collection")
    @Operation(summary = "Retrieve sanitized COD financial obligation details for a workspace order (ORDER_VIEW)")
    public ResponseEntity<MerchantCodCollectionView> getOrderCodCollection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID orderId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantCodCollectionView view = codCollectionService.getOrderCodCollection(actor, activeTenantId, orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view);
    }

    @GetMapping("/cod-collections")
    @Operation(summary = "List tenant COD collection obligations with signed cursor pagination (ORDER_VIEW)")
    public ResponseEntity<MerchantCodCollectionPageResponse> listCodCollections(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "status", required = false) CodCollectionStatus status,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantCodCollectionPageResponse page =
                codCollectionService.listTenantCodCollections(actor, activeTenantId, status, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }
}
