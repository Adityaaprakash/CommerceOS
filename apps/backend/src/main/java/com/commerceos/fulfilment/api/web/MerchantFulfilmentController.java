package com.commerceos.fulfilment.api.web;

import com.commerceos.fulfilment.application.FulfilmentDtos.CreateShipmentRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.DispatchShipmentRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.OrderShipmentsResponse;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentResponse;
import com.commerceos.fulfilment.application.FulfilmentService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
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
 * RBAC-enforced merchant REST endpoints for manual order fulfilment (partial/full shipment creation,
 * packing, atomic dispatch, and delivery confirmation).
 */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Fulfilment", description = "Tenant-scoped manual shipment lifecycle operations")
public class MerchantFulfilmentController {

    private final FulfilmentService fulfilmentService;

    public MerchantFulfilmentController(FulfilmentService fulfilmentService) {
        this.fulfilmentService = Objects.requireNonNull(fulfilmentService, "fulfilmentService must not be null");
    }

    @PostMapping("/orders/{orderId}/shipments")
    @Operation(summary = "Create a full or partial shipment for a confirmed order (requires Idempotency-Key)")
    public ResponseEntity<ShipmentResponse> createShipment(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader("Idempotency-Key")
                    String idempotencyKey,
            @PathVariable UUID orderId,
            @Valid @RequestBody CreateShipmentRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShipmentResponse response =
                fulfilmentService.createShipment(actor, activeTenantId, orderId, idempotencyKey, request);
        if (response.idempotentReplay()) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
        }
        return ResponseEntity.created(URI.create("/api/v1/merchant/shipments/" + response.id()))
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    @GetMapping("/orders/{orderId}/shipments")
    @Operation(summary = "List all shipments created for a tenant order")
    public ResponseEntity<OrderShipmentsResponse> listOrderShipments(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID orderId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        OrderShipmentsResponse response = fulfilmentService.listOrderShipments(actor, activeTenantId, orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/shipments/{shipmentId}")
    @Operation(summary = "Retrieve a single tenant-scoped shipment and its line allocations")
    public ResponseEntity<ShipmentResponse> getShipment(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID shipmentId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShipmentResponse response = fulfilmentService.getShipment(actor, activeTenantId, shipmentId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/shipments/{shipmentId}/pack")
    @Operation(summary = "Mark a DRAFT shipment as PACKED without deducting physical stock")
    public ResponseEntity<ShipmentResponse> packShipment(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable UUID shipmentId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShipmentResponse response = fulfilmentService.packShipment(actor, activeTenantId, shipmentId, idempotencyKey);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/shipments/{shipmentId}/dispatch")
    @Operation(summary = "Dispatch a PACKED shipment, deducting allocated inventory and issuing a sequential invoice")
    public ResponseEntity<ShipmentResponse> dispatchShipment(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable UUID shipmentId,
            @Valid @RequestBody(required = false) DispatchShipmentRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShipmentResponse response =
                fulfilmentService.dispatchShipment(actor, activeTenantId, shipmentId, idempotencyKey, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/shipments/{shipmentId}/deliver")
    @Operation(summary = "Confirm physical delivery of a dispatched shipment without altering COD collection state")
    public ResponseEntity<ShipmentResponse> deliverShipment(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable UUID shipmentId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShipmentResponse response =
                fulfilmentService.deliverShipment(actor, activeTenantId, shipmentId, idempotencyKey);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
