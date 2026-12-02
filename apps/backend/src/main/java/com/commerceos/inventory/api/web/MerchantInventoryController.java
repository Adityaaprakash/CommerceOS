package com.commerceos.inventory.api.web;

import com.commerceos.inventory.application.InventoryDtos.InventoryItemResponse;
import com.commerceos.inventory.application.InventoryDtos.InventoryPageResponse;
import com.commerceos.inventory.application.InventoryDtos.StockLocationListResponse;
import com.commerceos.inventory.application.InventoryDtos.StockMovementPageResponse;
import com.commerceos.inventory.application.InventoryQueryService;
import com.commerceos.inventory.application.StockLocationService;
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
 * Merchant read-only REST query endpoints for Phase 4A inventory balances, immutable stock
 * movement history, and stock locations.
 */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Inventory", description = "Tenant-scoped inventory balances, stock movements, and locations")
public class MerchantInventoryController {

    private final InventoryQueryService queryService;
    private final StockLocationService locationService;

    public MerchantInventoryController(InventoryQueryService queryService, StockLocationService locationService) {
        this.queryService = Objects.requireNonNull(queryService, "queryService must not be null");
        this.locationService = Objects.requireNonNull(locationService, "locationService must not be null");
    }

    @GetMapping("/inventory")
    @Operation(summary = "List tenant inventory balances with deterministic keyset pagination")
    public ResponseEntity<InventoryPageResponse> listInventory(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "locationId", required = false) UUID locationId,
            @RequestParam(value = "variantId", required = false) UUID variantId,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        InventoryPageResponse response =
                queryService.listInventory(actor, activeTenantId, locationId, variantId, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/inventory/{inventoryId}")
    @Operation(summary = "Get a single inventory balance item with ETag version")
    public ResponseEntity<InventoryItemResponse> getInventoryItem(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID inventoryId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        InventoryItemResponse response = queryService.getInventoryItem(actor, activeTenantId, inventoryId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @GetMapping("/inventory/{inventoryId}/movements")
    @Operation(summary = "List paginated immutable stock movement history for an inventory item")
    public ResponseEntity<StockMovementPageResponse> listMovements(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID inventoryId,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        StockMovementPageResponse response =
                queryService.listMovements(actor, activeTenantId, inventoryId, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/stock-locations")
    @Operation(summary = "List tenant stock locations")
    public ResponseEntity<StockLocationListResponse> listStockLocations(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "active", required = false) Boolean active) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        StockLocationListResponse response = locationService.listStockLocations(actor, activeTenantId, active);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
