package com.commerceos.inventory.api.web;

import com.commerceos.inventory.application.InventoryAdjustmentService;
import com.commerceos.inventory.application.InventoryDtos.CreateStockAdjustmentRequest;
import com.commerceos.inventory.application.InventoryDtos.InventoryAdjustmentResponse;
import com.commerceos.inventory.application.InventoryDtos.InventoryItemResponse;
import com.commerceos.inventory.application.InventoryDtos.InventoryPageResponse;
import com.commerceos.inventory.application.InventoryDtos.StockLocationListResponse;
import com.commerceos.inventory.application.InventoryDtos.StockLocationResponse;
import com.commerceos.inventory.application.InventoryDtos.StockMovementPageResponse;
import com.commerceos.inventory.application.InventoryDtos.StockOriginRequest;
import com.commerceos.inventory.application.InventoryDtos.UpdateInventoryThresholdRequest;
import com.commerceos.inventory.application.InventoryQueryService;
import com.commerceos.inventory.application.InventoryThresholdService;
import com.commerceos.inventory.application.StockLocationService;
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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant REST endpoints for inventory balances, immutable stock movement history, reasoned manual
 * stock adjustments, low-stock threshold updates, and stock locations.
 */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Inventory",
        description =
                "Tenant-scoped inventory balances, stock movements, manual adjustments, thresholds, and locations")
public class MerchantInventoryController {

    private final InventoryQueryService queryService;
    private final StockLocationService locationService;
    private final InventoryAdjustmentService adjustmentService;
    private final InventoryThresholdService thresholdService;

    public MerchantInventoryController(
            InventoryQueryService queryService,
            StockLocationService locationService,
            InventoryAdjustmentService adjustmentService,
            InventoryThresholdService thresholdService) {
        this.queryService = Objects.requireNonNull(queryService, "queryService must not be null");
        this.locationService = Objects.requireNonNull(locationService, "locationService must not be null");
        this.adjustmentService = Objects.requireNonNull(adjustmentService, "adjustmentService must not be null");
        this.thresholdService = Objects.requireNonNull(thresholdService, "thresholdService must not be null");
    }

    @GetMapping("/inventory")
    @Operation(summary = "List tenant inventory balances with deterministic keyset pagination and low-stock filtering")
    public ResponseEntity<InventoryPageResponse> listInventory(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "locationId", required = false) UUID locationId,
            @RequestParam(value = "variantId", required = false) UUID variantId,
            @RequestParam(value = "lowStock", required = false) Boolean lowStock,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        InventoryPageResponse response =
                queryService.listInventory(actor, activeTenantId, locationId, variantId, lowStock, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/inventory/adjustments")
    @Operation(summary = "Execute an idempotent reasoned manual inventory adjustment with commitment-floor enforcement")
    public ResponseEntity<InventoryAdjustmentResponse> adjustInventory(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateStockAdjustmentRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        InventoryAdjustmentResponse response = adjustmentService.adjustStock(actor, activeTenantId, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .header("Idempotent-Replay", Boolean.toString(response.idempotentReplay()))
                .body(response);
    }

    @PatchMapping("/inventory/{inventoryId}/threshold")
    @Operation(summary = "Update an inventory item's low-stock threshold (requires If-Match ETag version)")
    public ResponseEntity<InventoryItemResponse> updateThreshold(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID inventoryId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateInventoryThresholdRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        InventoryItemResponse response =
                thresholdService.updateThreshold(actor, activeTenantId, inventoryId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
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

    @PutMapping("/stock-locations/origin")
    @Operation(summary = "Create or update the single active stock origin; updates require If-Match")
    public ResponseEntity<StockLocationResponse> configureOrigin(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @Valid @RequestBody StockOriginRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        Long version = ifMatch == null ? null : TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        StockLocationResponse response = locationService.configureOrigin(actor, activeTenantId, version, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }
}
