package com.commerceos.inventory.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.VariantCreatedEvent;
import com.commerceos.inventory.domain.InventoryBalance;
import com.commerceos.inventory.domain.InventoryInputPolicy;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.StockLocation;
import com.commerceos.inventory.domain.StockMovement;
import com.commerceos.inventory.domain.StockMovementDelta;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockLocationJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockMovementJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Deterministic, idempotent, concurrency-safe inventory initialization for tracked catalog
 * variants (regular SKUs and {@code OPTION_COMPONENT} variants).
 */
@Service
public class InventoryInitializationService {

    private final CatalogReadFacade catalogReadFacade;
    private final StockLocationJdbcRepository locationRepository;
    private final InventoryItemJdbcRepository itemRepository;
    private final StockMovementJdbcRepository movementRepository;
    private final LowStockAlertCoordinator lowStockAlertCoordinator;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public InventoryInitializationService(
            CatalogReadFacade catalogReadFacade,
            StockLocationJdbcRepository locationRepository,
            InventoryItemJdbcRepository itemRepository,
            StockMovementJdbcRepository movementRepository,
            LowStockAlertCoordinator lowStockAlertCoordinator,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.locationRepository = Objects.requireNonNull(locationRepository, "locationRepository must not be null");
        this.itemRepository = Objects.requireNonNull(itemRepository, "itemRepository must not be null");
        this.movementRepository = Objects.requireNonNull(movementRepository, "movementRepository must not be null");
        this.lowStockAlertCoordinator =
                Objects.requireNonNull(lowStockAlertCoordinator, "lowStockAlertCoordinator must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Participates in the creating variant's transaction so new variants automatically receive a
     * zero-stock balance + {@code INITIALIZE} ledger entry whenever an active stock location exists,
     * while remaining a safe no-op when a tenant has not yet configured an origin stock location.
     */
    @EventListener
    public void onVariantCreated(VariantCreatedEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        tenantTxExecutor.executeInTenantTransactionWithoutResult(event.tenantId(), () -> {
            Optional<StockLocation> activeLoc = locationRepository.findActive(event.tenantId());
            if (activeLoc.isEmpty()) {
                return;
            }
            doInitializeIdempotently(
                    event.tenantId(),
                    event.variantId(),
                    activeLoc.get().id(),
                    0,
                    0,
                    ActorType.SYSTEM,
                    "catalog:variant-created",
                    null,
                    "Initial zero-stock balance on variant creation",
                    false);
        });
    }

    public InventoryItem initializeAtActiveLocation(UUID tenantId, UUID variantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            StockLocation activeLoc = locationRepository
                    .findActive(tenantId)
                    .orElseThrow(() -> CommerceOsException.validationFailed(
                            "Active stock location is required before initializing inventory.",
                            List.of(new FieldViolation(
                                    "/locationId",
                                    "No active stock location configured for tenant.",
                                    "ACTIVE_STOCK_LOCATION_REQUIRED"))));
            return doInitializeIdempotently(
                    tenantId,
                    variantId,
                    activeLoc.id(),
                    0,
                    0,
                    ActorType.SYSTEM,
                    "system:inventory-init",
                    null,
                    "Initial zero-stock balance",
                    false);
        });
    }

    public InventoryItem initializeAtLocation(
            UUID tenantId,
            UUID variantId,
            UUID locationId,
            int openingOnHand,
            int threshold,
            ActorType actorType,
            String actorId,
            String operationKey,
            String reason) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        Objects.requireNonNull(locationId, "locationId must not be null");
        Objects.requireNonNull(actorType, "actorType must not be null");

        List<FieldViolation> violations = new ArrayList<>();
        if (openingOnHand < 0) {
            violations.add(new FieldViolation("/openingOnHand", "Opening stock cannot be negative.", "NEGATIVE_STOCK"));
        }
        if (threshold < 0) {
            violations.add(new FieldViolation("/threshold", "Low-stock threshold cannot be negative.", "OUT_OF_RANGE"));
        }
        String cleanActor = InventoryInputPolicy.normalizeScalar(
                actorId, "/actorId", "Actor identifier", InventoryInputPolicy.MAX_ACTOR_ID, true, violations);
        String cleanReason = InventoryInputPolicy.normalizeScalar(
                reason, "/reason", "Reason", InventoryInputPolicy.MAX_REASON, true, violations);
        String cleanOpKey = operationKey == null
                ? null
                : InventoryInputPolicy.normalizeScalar(
                        operationKey,
                        "/operationKey",
                        "Operation key",
                        InventoryInputPolicy.MAX_OPERATION_KEY,
                        true,
                        violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Inventory initialization validation failed.", violations);
        }

        return tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> doInitializeIdempotently(
                        tenantId,
                        variantId,
                        locationId,
                        openingOnHand,
                        threshold,
                        actorType,
                        cleanActor,
                        cleanOpKey,
                        cleanReason,
                        openingOnHand > 0));
    }

    private InventoryItem doInitializeIdempotently(
            UUID tenantId,
            UUID variantId,
            UUID locationId,
            int openingOnHand,
            int threshold,
            ActorType actorType,
            String actorId,
            String explicitOperationKey,
            String reason,
            boolean rejectExistingIfNonZeroOpening) {
        catalogReadFacade
                .findVariantSnapshot(tenantId, variantId)
                .orElseThrow(() -> CommerceOsException.validationFailed(
                        "Variant was not found in this tenant workspace.",
                        List.of(new FieldViolation(
                                "/variantId", "Variant not found in tenant.", "VARIANT_NOT_FOUND"))));
        locationRepository
                .findById(tenantId, locationId)
                .orElseThrow(() -> CommerceOsException.validationFailed(
                        "Stock location was not found in this tenant workspace.",
                        List.of(new FieldViolation(
                                "/locationId", "Stock location not found in tenant.", "LOCATION_NOT_FOUND"))));

        Instant now = clock.instant();
        InventoryBalance initialBalance = new InventoryBalance(openingOnHand, 0, 0, 0, threshold);
        boolean initialLowStockAlert = threshold > 0 && openingOnHand > 0 && openingOnHand <= threshold;
        InventoryItem candidate = new InventoryItem(
                UUID.randomUUID(), tenantId, variantId, locationId, initialBalance, initialLowStockAlert, 1L, now, now);

        Optional<InventoryItem> insertedOpt = itemRepository.insertIfAbsent(candidate);
        if (insertedOpt.isPresent()) {
            InventoryItem inserted = insertedOpt.get();
            String opKey = explicitOperationKey != null ? explicitOperationKey : "init:" + inserted.id();
            movementRepository.insert(new StockMovement(
                    UUID.randomUUID(),
                    tenantId,
                    inserted.id(),
                    StockMovementType.INITIALIZE,
                    new StockMovementDelta(openingOnHand, 0, 0, 0),
                    openingOnHand,
                    0,
                    0,
                    0,
                    "INVENTORY_INIT",
                    inserted.id(),
                    actorType,
                    actorId,
                    opKey,
                    reason,
                    now));
            if (initialLowStockAlert) {
                lowStockAlertCoordinator.recordTransition(
                        tenantId, false, inserted, StockMovementType.INITIALIZE.name(), opKey, now);
            }
            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    actorId,
                    actorType,
                    null,
                    "INVENTORY_INITIALIZED",
                    "inventory:" + inserted.id(),
                    AuditResult.SUCCESS,
                    Map.of(
                            "variantId", variantId.toString(),
                            "locationId", locationId.toString(),
                            "openingOnHand", openingOnHand),
                    now,
                    MDC.get("traceId")));
            return inserted;
        }

        InventoryItem existing = itemRepository
                .findByVariantAndLocation(tenantId, variantId, locationId)
                .orElseThrow(() -> new IllegalStateException("Existing inventory item vanished concurrently."));
        if (rejectExistingIfNonZeroOpening) {
            throw CommerceOsException.conflict(
                    "Inventory item already exists for variant " + variantId + " at location " + locationId + ".");
        }
        return existing;
    }
}
