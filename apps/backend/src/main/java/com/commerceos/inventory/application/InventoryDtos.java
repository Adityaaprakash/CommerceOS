package com.commerceos.inventory.application;

import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.shared.audit.ActorType;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 DTOs and application contracts for Phase 4A stock locations, inventory balances,
 * immutable stock movements, and ledger reconciliation.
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
}
