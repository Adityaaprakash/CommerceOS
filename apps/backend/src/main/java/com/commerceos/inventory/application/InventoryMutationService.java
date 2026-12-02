package com.commerceos.inventory.application;

import com.commerceos.inventory.application.InventoryDtos.StockMutationEntry;
import com.commerceos.inventory.domain.InventoryBalance;
import com.commerceos.inventory.domain.InventoryInputPolicy;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.LowStockAlertPolicy;
import com.commerceos.inventory.domain.LowStockAlertPolicy.AlertTransition;
import com.commerceos.inventory.domain.StockMovement;
import com.commerceos.inventory.domain.StockMovementDelta;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockMovementJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Internal atomic stock mutation engine pairing deterministic ascending {@code FOR UPDATE} row
 * locks with conditional balance updates, immutable {@code stock_movements} ledger inserts, and
 * centralized low-stock outbox alert evaluation in one PostgreSQL transaction.
 */
@Service
public class InventoryMutationService {

    private final InventoryItemJdbcRepository itemRepository;
    private final StockMovementJdbcRepository movementRepository;
    private final LowStockAlertCoordinator lowStockAlertCoordinator;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final Clock clock;

    public InventoryMutationService(
            InventoryItemJdbcRepository itemRepository,
            StockMovementJdbcRepository movementRepository,
            LowStockAlertCoordinator lowStockAlertCoordinator,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock) {
        this.itemRepository = Objects.requireNonNull(itemRepository, "itemRepository must not be null");
        this.movementRepository = Objects.requireNonNull(movementRepository, "movementRepository must not be null");
        this.lowStockAlertCoordinator =
                Objects.requireNonNull(lowStockAlertCoordinator, "lowStockAlertCoordinator must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public record AppliedStockMutation(
            InventoryItem updatedItem, StockMovement movement, boolean lowStockAlertTriggered, UUID lowStockEventId) {}

    public InventoryItem applyMutation(UUID tenantId, ActorType actorType, String actorId, StockMutationEntry entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        return applyMutationsAtomically(tenantId, actorType, actorId, List.of(entry))
                .getFirst();
    }

    /**
     * Applies one or more stock mutations atomically using canonical ascending {@code inventoryId}
     * {@code FOR UPDATE} row locks. Rejecting any item rolls back all balances, ledger entries, and
     * outbox alert events.
     */
    public List<InventoryItem> applyMutationsAtomically(
            UUID tenantId, ActorType actorType, String actorId, List<StockMutationEntry> entries) {
        return applyMutationsWithDetailsAtomically(tenantId, actorType, actorId, entries).stream()
                .map(AppliedStockMutation::updatedItem)
                .toList();
    }

    public List<AppliedStockMutation> applyMutationsWithDetailsAtomically(
            UUID tenantId, ActorType actorType, String actorId, List<StockMutationEntry> entries) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(actorType, "actorType must not be null");
        if (entries == null || entries.isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "At least one stock mutation entry is required.",
                    List.of(new FieldViolation("/mutations", "Mutation list cannot be empty.", "REQUIRED")));
        }
        String cleanActorId = validateMutationBatchInputs(actorId, entries);

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            List<UUID> sortedIds = entries.stream()
                    .map(StockMutationEntry::inventoryId)
                    .distinct()
                    .sorted(Comparator.naturalOrder())
                    .toList();
            List<InventoryItem> lockedRows = itemRepository.lockByIdsAscending(tenantId, sortedIds);
            Map<UUID, InventoryItem> currentById = new LinkedHashMap<>(lockedRows.size());
            for (InventoryItem item : lockedRows) {
                currentById.put(item.id(), item);
            }
            for (UUID requiredId : sortedIds) {
                if (!currentById.containsKey(requiredId)) {
                    throw CommerceOsException.notFound("Inventory item " + requiredId + " was not found.");
                }
            }

            Instant now = clock.instant();
            List<AppliedStockMutation> updatedResults = new ArrayList<>(entries.size());
            for (StockMutationEntry entry : entries) {
                InventoryItem current = currentById.get(entry.inventoryId());
                AppliedStockMutation applied =
                        executeSingleLockedStep(tenantId, current, entry, actorType, cleanActorId, now);
                currentById.put(entry.inventoryId(), applied.updatedItem());
                updatedResults.add(applied);
            }
            return List.copyOf(updatedResults);
        });
    }

    private AppliedStockMutation executeSingleLockedStep(
            UUID tenantId,
            InventoryItem current,
            StockMutationEntry entry,
            ActorType actorType,
            String cleanActorId,
            Instant now) {
        StockMovementDelta delta = new StockMovementDelta(
                entry.deltaOnHand(), entry.deltaReserved(), entry.deltaAllocated(), entry.deltaQuarantine());
        delta.validateForType(entry.type());
        InventoryBalance nextBalance = current.balance().applyDelta(delta);
        AlertTransition transition = LowStockAlertPolicy.evaluateTransition(current.lowStockAlertActive(), nextBalance);

        int updatedRows = itemRepository.applyBalanceUpdate(
                tenantId, current.id(), current.version(), nextBalance, transition.nextAlertActive(), now);
        if (updatedRows != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.STOCK_UNAVAILABLE,
                    "Inventory balance update failed availability or version check for " + current.id() + ".");
        }

        String opKey = entry.operationKey().trim();
        StockMovement movement = new StockMovement(
                UUID.randomUUID(),
                tenantId,
                current.id(),
                entry.type(),
                delta,
                nextBalance.onHand(),
                nextBalance.reserved(),
                nextBalance.allocated(),
                nextBalance.quarantine(),
                entry.referenceType().trim(),
                entry.referenceId(),
                actorType,
                cleanActorId,
                opKey,
                entry.reason().trim(),
                now);
        try {
            movementRepository.insert(movement);
        } catch (DuplicateKeyException ex) {
            throw CommerceOsException.conflict("Duplicate inventory operation key '" + opKey + "'.");
        }

        InventoryItem updatedItem = new InventoryItem(
                current.id(),
                current.tenantId(),
                current.variantId(),
                current.locationId(),
                nextBalance,
                transition.nextAlertActive(),
                current.version() + 1L,
                current.createdAt(),
                now);
        UUID eventId = lowStockAlertCoordinator
                .recordTransition(
                        tenantId,
                        current.lowStockAlertActive(),
                        updatedItem,
                        entry.type().name(),
                        opKey,
                        now)
                .orElse(null);
        return new AppliedStockMutation(updatedItem, movement, transition.triggered(), eventId);
    }

    private static String validateMutationBatchInputs(String actorId, List<StockMutationEntry> entries) {
        List<FieldViolation> violations = new ArrayList<>();
        String cleanActor = InventoryInputPolicy.normalizeScalar(
                actorId, "/actorId", "Actor identifier", InventoryInputPolicy.MAX_ACTOR_ID, true, violations);
        Set<String> seenOpKeys = new LinkedHashSet<>();
        for (int i = 0; i < entries.size(); i++) {
            StockMutationEntry entry = entries.get(i);
            String ptr = "/mutations/" + i;
            if (entry == null) {
                violations.add(new FieldViolation(ptr, "Mutation entry cannot be null.", "REQUIRED"));
                continue;
            }
            if (entry.inventoryId() == null) {
                violations.add(new FieldViolation(ptr + "/inventoryId", "Inventory ID is required.", "REQUIRED"));
            }
            if (entry.type() == null) {
                violations.add(new FieldViolation(ptr + "/type", "Movement type is required.", "REQUIRED"));
            }
            InventoryInputPolicy.normalizeScalar(
                    entry.referenceType(),
                    ptr + "/referenceType",
                    "Reference type",
                    InventoryInputPolicy.MAX_REFERENCE_TYPE,
                    true,
                    violations);
            String cleanOp = InventoryInputPolicy.normalizeScalar(
                    entry.operationKey(),
                    ptr + "/operationKey",
                    "Operation key",
                    InventoryInputPolicy.MAX_OPERATION_KEY,
                    true,
                    violations);
            if (cleanOp != null && !seenOpKeys.add(cleanOp)) {
                violations.add(new FieldViolation(
                        ptr + "/operationKey", "Duplicate operationKey in mutation batch.", "DUPLICATE_OPERATION_KEY"));
            }
            InventoryInputPolicy.normalizeScalar(
                    entry.reason(), ptr + "/reason", "Reason", InventoryInputPolicy.MAX_REASON, true, violations);
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid stock mutation request.", violations);
        }
        return cleanActor;
    }
}
