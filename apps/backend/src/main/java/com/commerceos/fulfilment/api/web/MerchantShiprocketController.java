package com.commerceos.fulfilment.api.web;

import com.commerceos.fulfilment.application.FulfilmentDtos.AssignShiprocketAwbRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.CreateShiprocketShipmentRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentResponse;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShiprocketServiceabilityResponse;
import com.commerceos.fulfilment.application.ShiprocketShipmentOrchestrationService;
import com.commerceos.fulfilment.domain.ShippingMode;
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
 * RBAC-enforced merchant REST endpoints for Shiprocket serviceability lookup, external shipment
 * registration, AWB assignment, and pickup scheduling using two-transaction leased coordination.
 */
@RestController
@RequestMapping("/api/v1/merchant/shipments")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Shiprocket Fulfilment",
        description = "Leased Shiprocket order creation, courier serviceability, AWB assignment, and pickup")
public class MerchantShiprocketController {

    private final ShiprocketShipmentOrchestrationService orchestrationService;

    public MerchantShiprocketController(ShiprocketShipmentOrchestrationService orchestrationService) {
        this.orchestrationService =
                Objects.requireNonNull(orchestrationService, "orchestrationService must not be null");
    }

    @GetMapping("/{shipmentId}/shiprocket/serviceability")
    @Operation(summary = "Check available Shiprocket couriers from stock origin PIN to shipment delivery PIN")
    public ResponseEntity<ShiprocketServiceabilityResponse> checkServiceability(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID shipmentId,
            @RequestParam(value = "mode", required = false) ShippingMode mode) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShiprocketServiceabilityResponse res =
                orchestrationService.checkServiceability(actor, activeTenantId, shipmentId, mode);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(res);
    }

    @PostMapping("/{shipmentId}/shiprocket/create")
    @Operation(summary = "Register a DRAFT or PACKED CommerceOS shipment in Shiprocket without deducting inventory")
    public ResponseEntity<ShipmentResponse> createExternalShipment(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable UUID shipmentId,
            @Valid @RequestBody(required = false) CreateShiprocketShipmentRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShipmentResponse res =
                orchestrationService.createExternalShipment(actor, activeTenantId, shipmentId, idempotencyKey, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(res);
    }

    @PostMapping("/{shipmentId}/shiprocket/assign-awb")
    @Operation(summary = "Assign courier and AWB tracking code via Shiprocket without prematurely dispatching stock")
    public ResponseEntity<ShipmentResponse> assignAwb(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID shipmentId,
            @Valid @RequestBody(required = false) AssignShiprocketAwbRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShipmentResponse res = orchestrationService.assignAwb(actor, activeTenantId, shipmentId, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(res);
    }

    @PostMapping("/{shipmentId}/shiprocket/schedule-pickup")
    @Operation(summary = "Schedule courier pickup via Shiprocket for an AWB-assigned shipment")
    public ResponseEntity<ShipmentResponse> schedulePickup(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID shipmentId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShipmentResponse res = orchestrationService.schedulePickup(actor, activeTenantId, shipmentId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(res);
    }
}
