package com.commerceos.inventory.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.VariantSummary;
import com.commerceos.inventory.application.InventoryDtos.InventoryItemResponse;
import com.commerceos.inventory.application.InventoryDtos.InventoryPageResponse;
import com.commerceos.inventory.application.InventoryDtos.StockMovementPageResponse;
import com.commerceos.inventory.application.InventoryDtos.StockMovementResponse;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.StockMovement;
import com.commerceos.inventory.internal.persistence.InventoryCursorCodec;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository.InventoryItemWithLocation;
import com.commerceos.inventory.internal.persistence.StockMovementJdbcRepository;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Merchant read-only query service for inventory balances and immutable stock movements using
 * batched catalog metadata lookups (zero N+1 queries) and tenant-bound keyset cursors.
 */
@Service
public class InventoryQueryService {

    private static final String INVENTORY_CURSOR_SCOPE = "INVENTORY_ITEMS";
    private static final String MOVEMENT_CURSOR_SCOPE = "STOCK_MOVEMENTS";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final InventoryItemJdbcRepository itemRepository;
    private final StockMovementJdbcRepository movementRepository;
    private final CatalogReadFacade catalogReadFacade;
    private final InventoryCursorCodec cursorCodec;
    private final TenantTransactionExecutor tenantTxExecutor;

    public InventoryQueryService(
            MerchantAuthorizationGuard authorizationGuard,
            InventoryItemJdbcRepository itemRepository,
            StockMovementJdbcRepository movementRepository,
            CatalogReadFacade catalogReadFacade,
            InventoryCursorCodec cursorCodec,
            TenantTransactionExecutor tenantTxExecutor) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.itemRepository = Objects.requireNonNull(itemRepository, "itemRepository must not be null");
        this.movementRepository = Objects.requireNonNull(movementRepository, "movementRepository must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public InventoryPageResponse listInventory(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID locationIdFilter,
            UUID variantIdFilter,
            Boolean lowStockFilter,
            String cursor,
            Integer limit) {
        authorizationGuard.requireAnyPermission(actor, tenantId, StockLocationService.INVENTORY_READ_PERMISSIONS);
        int pageSize = normalizeLimit(limit);
        String fingerprint =
                "location=" + locationIdFilter + ";variant=" + variantIdFilter + ";lowStock=" + lowStockFilter;
        DecodedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeAndVerify(cursor, tenantId, INVENTORY_CURSOR_SCOPE, fingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<InventoryItemWithLocation> rows = itemRepository.listKeyset(
                    tenantId,
                    locationIdFilter,
                    variantIdFilter,
                    lowStockFilter,
                    decoded == null ? null : decoded.timestamp(),
                    decoded == null ? null : decoded.id(),
                    pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<InventoryItemWithLocation> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
            List<UUID> variantIds =
                    pageItems.stream().map(r -> r.item().variantId()).distinct().toList();
            Map<UUID, VariantSummary> summaries = catalogReadFacade.findVariantSummariesByIds(tenantId, variantIds);
            List<InventoryItemResponse> responses = pageItems.stream()
                    .map(r -> toItemResponse(r, summaries.get(r.item().variantId())))
                    .toList();
            String nextCursor = hasMore
                    ? cursorCodec.encode(
                            tenantId,
                            INVENTORY_CURSOR_SCOPE,
                            fingerprint,
                            pageItems.getLast().item().createdAt(),
                            pageItems.getLast().item().id())
                    : null;
            return new InventoryPageResponse(responses, nextCursor, hasMore);
        });
    }

    public InventoryItemResponse getInventoryItem(AuthenticatedActor actor, UUID tenantId, UUID inventoryId) {
        Objects.requireNonNull(inventoryId, "inventoryId must not be null");
        authorizationGuard.requireAnyPermission(actor, tenantId, StockLocationService.INVENTORY_READ_PERMISSIONS);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            InventoryItemWithLocation view = itemRepository
                    .findViewById(tenantId, inventoryId)
                    .orElseThrow(() -> CommerceOsException.notFound("Inventory item was not found."));
            Map<UUID, VariantSummary> summaries = catalogReadFacade.findVariantSummariesByIds(
                    tenantId, List.of(view.item().variantId()));
            return toItemResponse(view, summaries.get(view.item().variantId()));
        });
    }

    public StockMovementPageResponse listMovements(
            AuthenticatedActor actor, UUID tenantId, UUID inventoryId, String cursor, Integer limit) {
        Objects.requireNonNull(inventoryId, "inventoryId must not be null");
        authorizationGuard.requireAnyPermission(actor, tenantId, StockLocationService.INVENTORY_READ_PERMISSIONS);
        int pageSize = normalizeLimit(limit);
        String fingerprint = "inventoryId=" + inventoryId;
        DecodedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeAndVerify(cursor, tenantId, MOVEMENT_CURSOR_SCOPE, fingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            itemRepository
                    .findById(tenantId, inventoryId)
                    .orElseThrow(() -> CommerceOsException.notFound("Inventory item was not found."));
            List<StockMovement> rows = movementRepository.listKeyset(
                    tenantId,
                    inventoryId,
                    decoded == null ? null : decoded.timestamp(),
                    decoded == null ? null : decoded.id(),
                    pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<StockMovement> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
            List<StockMovementResponse> responses = pageItems.stream()
                    .map(InventoryQueryService::toMovementResponse)
                    .toList();
            String nextCursor = hasMore
                    ? cursorCodec.encode(
                            tenantId,
                            MOVEMENT_CURSOR_SCOPE,
                            fingerprint,
                            pageItems.getLast().occurredAt(),
                            pageItems.getLast().id())
                    : null;
            return new StockMovementPageResponse(responses, nextCursor, hasMore);
        });
    }

    static InventoryItemResponse toItemResponse(InventoryItemWithLocation view, VariantSummary summary) {
        InventoryItem item = view.item();
        return new InventoryItemResponse(
                item.id(),
                item.variantId(),
                summary == null ? null : summary.sku(),
                summary == null ? null : summary.productId(),
                summary == null ? null : summary.productTitle(),
                item.locationId(),
                view.locationCode(),
                view.locationName(),
                item.balance().onHand(),
                item.balance().reserved(),
                item.balance().allocated(),
                item.available(),
                item.balance().quarantine(),
                item.balance().threshold(),
                item.isLowStock(),
                item.lowStockAlertActive(),
                item.version(),
                item.createdAt(),
                item.updatedAt());
    }

    static StockMovementResponse toMovementResponse(StockMovement m) {
        return new StockMovementResponse(
                m.id(),
                m.inventoryId(),
                m.type(),
                m.delta().deltaOnHand(),
                m.delta().deltaReserved(),
                m.delta().deltaAllocated(),
                m.delta().deltaQuarantine(),
                m.resultingOnHand(),
                m.resultingReserved(),
                m.resultingAllocated(),
                m.resultingQuarantine(),
                m.referenceType(),
                m.referenceId(),
                m.actorType(),
                m.actorId(),
                m.operationKey(),
                m.reason(),
                m.occurredAt());
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw CommerceOsException.validationFailed(
                    "Page size limit is out of bounds.",
                    List.of(new FieldViolation(
                            "/limit", "Limit must be between 1 and " + MAX_PAGE_SIZE + ".", "OUT_OF_RANGE")));
        }
        return limit;
    }
}
