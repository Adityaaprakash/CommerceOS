package com.commerceos.inventory.application;

import com.commerceos.inventory.domain.InventoryAdjustmentBucket;
import com.commerceos.inventory.domain.InventoryAdjustmentReason;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.shared.audit.ActorType;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 DTOs and application contracts for Phase 4A/4C stock locations, inventory balances,
 * immutable stock movements, manual stock adjustments, threshold configuration, and reconciliation.
 */
public final class InventoryDtos {

    private InventoryDtos() {}

    public record CreateStockLocationCommand(
            UUID tenantId,
            String code,
            String name,
            String addressLine1,
            String addressLine2,
            String city,
            String stateCode,
            String postalCode,
            String countryCode,
            boolean active) {}

    public record StockOriginRequest(
            String name,
            String addressLine1,
            String addressLine2,
            String city,
            String stateCode,
            String postalCode,
            String countryCode) {}

    @Schema(description = "Tenant-scoped stock location (only one active location per tenant in v1).")
    public record StockLocationResponse(
            UUID id,
            String code,
            String name,
            String addressLine1,
            String addressLine2,
            String city,
            String stateCode,
            String postalCode,
            String countryCode,
            boolean active,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "List of tenant stock locations.")
    public record StockLocationListResponse(List<StockLocationResponse> items) {}

    @Schema(description = "Authoritative inventory balance snapshot for a tracked catalog variant at a stock location.")
    public record InventoryItemResponse(
            UUID id,
            UUID variantId,
            String sku,
            UUID productId,
            String productTitle,
            UUID locationId,
            String locationCode,
            String locationName,
            int onHand,
            int reserved,
            int allocated,
            int available,
            int quarantine,
            int threshold,
            boolean lowStock,
            boolean lowStockAlertActive,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset-paginated list of tenant inventory items.")
    public record InventoryPageResponse(List<InventoryItemResponse> items, String nextCursor, boolean hasMore) {}

    @Schema(description = "Immutable stock movement ledger entry.")
    public record StockMovementResponse(
            UUID id,
            UUID inventoryId,
            StockMovementType type,
            int deltaOnHand,
            int deltaReserved,
            int deltaAllocated,
            int deltaQuarantine,
            int resultingOnHand,
            int resultingReserved,
            int resultingAllocated,
            int resultingQuarantine,
            String referenceType,
            UUID referenceId,
            ActorType actorType,
            String actorId,
            String operationKey,
            String reason,
            Instant occurredAt) {}

    @Schema(description = "Keyset-paginated immutable stock movement ledger history.")
    public record StockMovementPageResponse(List<StockMovementResponse> items, String nextCursor, boolean hasMore) {}

    public record StockMutationEntry(
            UUID inventoryId,
            StockMovementType type,
            int deltaOnHand,
            int deltaReserved,
            int deltaAllocated,
            int deltaQuarantine,
            String referenceType,
            UUID referenceId,
            String operationKey,
            String reason) {}

    @Schema(description = "Request to execute an idempotent reasoned manual inventory adjustment.")
    public record CreateStockAdjustmentRequest(
            @NotNull(message = "inventoryId is required.") UUID inventoryId,
            @NotNull(message = "reasonCode is required.") InventoryAdjustmentReason reasonCode,
            @NotNull(message = "quantityDelta is required.") Integer quantityDelta,

            @Schema(description = "Optional target bucket (ON_HAND default; QUARANTINE allowed for DAMAGE_WRITE_OFF).")
            InventoryAdjustmentBucket bucket,

            @NotBlank(message = "reason is required.")
            @Size(max = 300, message = "reason must not exceed 300 characters.")
            String reason,

            @NotBlank(message = "operationKey is required.")
            @Size(max = 128, message = "operationKey must not exceed 128 characters.")
            String operationKey) {}

    @Schema(description = "Result of a manual inventory adjustment including ledger movement and low-stock state.")
    public record InventoryAdjustmentResponse(
            UUID adjustmentId,
            UUID movementId,
            UUID inventoryId,
            UUID variantId,
            UUID locationId,
            InventoryAdjustmentReason reasonCode,
            String operationKey,
            String reason,
            int deltaOnHand,
            int deltaReserved,
            int deltaAllocated,
            int deltaQuarantine,
            int resultingOnHand,
            int resultingReserved,
            int resultingAllocated,
            int resultingQuarantine,
            int resultingAvailable,
            int threshold,
            boolean lowStock,
            boolean lowStockAlertActive,
            boolean lowStockAlertTriggered,
            UUID lowStockEventId,
            long version,
            boolean idempotentReplay,
            Instant occurredAt) {}

    @Schema(description = "Request to update an inventory item low-stock threshold (requires If-Match ETag version).")
    public record UpdateInventoryThresholdRequest(
            @NotNull(message = "threshold is required.") @Min(value = 0, message = "threshold must be non-negative.")
            Integer threshold) {}
}
