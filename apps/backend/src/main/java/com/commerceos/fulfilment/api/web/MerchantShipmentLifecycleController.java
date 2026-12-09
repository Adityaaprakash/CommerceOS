package com.commerceos.fulfilment.api.web;

import com.commerceos.fulfilment.application.FulfilmentDtos.ManualFallbackRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.RecordShipmentExceptionRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.RecordShipmentRtoRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentResponse;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentTrackingHistoryResponse;
import com.commerceos.fulfilment.application.ShipmentLifecycleExceptionService;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * RBAC-enforced merchant REST endpoints for delivery exception recording, RTO / physical return
 * receipt (with Phase 7C inspection handoff), guarded manual fallback, and tracking history lookup.
 */
@RestController
@RequestMapping("/api/v1/merchant/shipments")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Shipment Exceptions & Fallback",
        description = "Delivery exceptions, RTO handling, manual fallback, and tracking history")
public class MerchantShipmentLifecycleController {

    private final ShipmentLifecycleExceptionService exceptionService;

    public MerchantShipmentLifecycleController(ShipmentLifecycleExceptionService exceptionService) {
        this.exceptionService = Objects.requireNonNull(exceptionService, "exceptionService must not be null");
    }

    @GetMapping("/{shipmentId}/tracking")
    @Operation(summary = "Retrieve immutable shipping tracking events for a tenant shipment")
    public ResponseEntity<ShipmentTrackingHistoryResponse> listTracking(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID shipmentId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(exceptionService.listTrackingEvents(actor, activeTenantId, shipmentId));
    }

    @PostMapping("/{shipmentId}/exception")
    @Operation(summary = "Record a delivery exception on a SHIPPED shipment")
    public ResponseEntity<ShipmentResponse> recordException(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID shipmentId,
            @Valid @RequestBody(required = false) RecordShipmentExceptionRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(exceptionService.recordException(actor, activeTenantId, shipmentId, request));
    }

    @PostMapping("/{shipmentId}/rto")
    @Operation(summary = "Initiate RTO or record physical RETURNED_TO_ORIGIN receipt without blind restocking")
    public ResponseEntity<ShipmentResponse> recordRto(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID shipmentId,
            @Valid @RequestBody(required = false) RecordShipmentRtoRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(exceptionService.recordRto(actor, activeTenantId, shipmentId, request));
    }

    @PostMapping("/{shipmentId}/manual-fallback")
    @Operation(
            summary = "Switch a pre-dispatch shipment to manual courier fallback when no Shiprocket op is unresolved")
    public ResponseEntity<ShipmentResponse> switchToManualFallback(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID shipmentId,
            @Valid @RequestBody ManualFallbackRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(exceptionService.switchToManualFallback(actor, activeTenantId, shipmentId, request));
    }
}
