package com.commerceos.inventory.application;

import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.InventoryReconciliationReport;
import com.commerceos.inventory.domain.ReservationReconciliationReport;
import com.commerceos.inventory.domain.StockLocation;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository.InventoryItemWithLocation;
import com.commerceos.inventory.internal.persistence.StockLocationJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Narrow public facade exported by {@code inventory} for downstream modules
 * ({@code orders}, {@code fulfilment}, {@code checkout}, {@code platformops}).
 */
@Service
public class InventoryReadFacade {

    private final StockLocationJdbcRepository locationRepository;
    private final InventoryItemJdbcRepository itemRepository;
    private final InventoryReconciliationService reconciliationService;
    private final TenantTransactionExecutor tenantTxExecutor;

    public InventoryReadFacade(
            StockLocationJdbcRepository locationRepository,
            InventoryItemJdbcRepository itemRepository,
            InventoryReconciliationService reconciliationService,
            TenantTransactionExecutor tenantTxExecutor) {
        this.locationRepository = Objects.requireNonNull(locationRepository, "locationRepository must not be null");
        this.itemRepository = Objects.requireNonNull(itemRepository, "itemRepository must not be null");
        this.reconciliationService =
                Objects.requireNonNull(reconciliationService, "reconciliationService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record StockLocationSummary(
            UUID id,
            String code,
            String name,
            String stateCode,
            String postalCode,
            String countryCode,
            boolean active) {}

    public record StockLocationAddress(
            UUID id,
            String code,
            String name,
            String addressLine1,
            String addressLine2,
            String city,
            String stateCode,
            String postalCode,
            String countryCode,
            boolean active) {}

    public record InventorySnapshot(
            UUID inventoryId,
            UUID variantId,
            UUID locationId,
            int onHand,
            int reserved,
            int allocated,
            int available,
            int quarantine,
            int threshold,
            long version) {}

    public record InventoryExportRow(
            UUID inventoryId,
            UUID variantId,
            UUID locationId,
            String locationCode,
            String locationName,
            boolean locationActive,
            int onHand,
            int reserved,
            int allocated,
            int available,
            int quarantine,
            int threshold,
            boolean lowStock,
            java.time.Instant createdAt,
            java.time.Instant updatedAt) {}

    public Optional<StockLocationSummary> findActiveStockLocation(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> locationRepository.findActive(tenantId).map(InventoryReadFacade::toLocationSummary));
    }

    public Optional<StockLocationAddress> findStockLocationAddress(UUID tenantId, UUID locationId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(locationId, "locationId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> locationRepository.findById(tenantId, locationId).map(InventoryReadFacade::toLocationAddress));
    }

    public Optional<StockLocationAddress> findActiveStockLocationAddress(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> locationRepository.findActive(tenantId).map(InventoryReadFacade::toLocationAddress));
    }

    public Optional<InventorySnapshot> findActiveInventoryForVariant(UUID tenantId, UUID variantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> itemRepository
                        .findActiveByVariant(tenantId, variantId)
                        .map(InventoryItemWithLocation::item)
                        .map(InventoryReadFacade::toInventorySnapshot));
    }

    public java.util.Map<UUID, InventorySnapshot> findActiveInventoryByVariantIds(
            UUID tenantId, java.util.Collection<UUID> variantIds) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (variantIds == null || variantIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.List<UUID> distinctIds = variantIds.stream().distinct().toList();
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            java.util.Map<UUID, InventorySnapshot> map = new java.util.LinkedHashMap<>();
            for (InventoryItemWithLocation row : itemRepository.findActiveByVariantIds(tenantId, distinctIds)) {
                map.put(row.item().variantId(), toInventorySnapshot(row.item()));
            }
            return java.util.Map.copyOf(map);
        });
    }

    public Optional<InventorySnapshot> findInventoryById(UUID tenantId, UUID inventoryId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(inventoryId, "inventoryId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> itemRepository.findById(tenantId, inventoryId).map(InventoryReadFacade::toInventorySnapshot));
    }

    public InventoryReconciliationReport reconcileTenantInventory(UUID tenantId) {
        return reconciliationService.reconcileTenant(tenantId);
    }

    public ReservationReconciliationReport reconcileTenantReservations(UUID tenantId) {
        return reconciliationService.reconcileTenantReservations(tenantId);
    }

    public java.util.List<InventoryExportRow> listInventoryForExport(
            UUID tenantId,
            UUID locationIdFilter,
            Boolean lowStockFilter,
            java.time.Instant snapshotAt,
            java.time.Instant cursorCreatedAt,
            UUID cursorId,
            int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(snapshotAt, "snapshotAt must not be null");
        int bounded = Math.max(1, Math.min(batchSize, 500));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> itemRepository
                        .listForExportSnapshot(
                                tenantId,
                                locationIdFilter,
                                lowStockFilter,
                                snapshotAt,
                                cursorCreatedAt,
                                cursorId,
                                bounded)
                        .stream()
                        .map(r -> new InventoryExportRow(
                                r.item().id(),
                                r.item().variantId(),
                                r.item().locationId(),
                                r.locationCode(),
                                r.locationName(),
                                r.locationActive(),
                                r.item().balance().onHand(),
                                r.item().balance().reserved(),
                                r.item().balance().allocated(),
                                r.item().available(),
                                r.item().balance().quarantine(),
                                r.item().balance().threshold(),
                                r.item().isLowStock(),
                                r.item().createdAt(),
                                r.item().updatedAt()))
                        .toList());
    }

    private static StockLocationSummary toLocationSummary(StockLocation loc) {
        return new StockLocationSummary(
                loc.id(), loc.code(), loc.name(), loc.stateCode(), loc.postalCode(), loc.countryCode(), loc.active());
    }

    private static StockLocationAddress toLocationAddress(StockLocation loc) {
        return new StockLocationAddress(
                loc.id(),
                loc.code(),
                loc.name(),
                loc.addressLine1(),
                loc.addressLine2(),
                loc.city(),
                loc.stateCode(),
                loc.postalCode(),
                loc.countryCode(),
                loc.active());
    }

    private static InventorySnapshot toInventorySnapshot(InventoryItem item) {
        return new InventorySnapshot(
                item.id(),
                item.variantId(),
                item.locationId(),
                item.balance().onHand(),
                item.balance().reserved(),
                item.balance().allocated(),
                item.available(),
                item.balance().quarantine(),
                item.balance().threshold(),
                item.version());
    }
}
