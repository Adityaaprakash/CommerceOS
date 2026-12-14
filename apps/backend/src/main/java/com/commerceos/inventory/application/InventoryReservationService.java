package com.commerceos.inventory.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.application.CatalogAddonDtos.ComponentRequirement;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidateProductConfigurationCommand;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidatedProductConfiguration;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.VariantSummary;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.inventory.application.InventoryDtos.StockMutationEntry;
import com.commerceos.inventory.domain.InventoryInputPolicy;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.ReservationDemand;
import com.commerceos.inventory.domain.ReservationDemand.AggregatedDemandItem;
import com.commerceos.inventory.domain.ReservationDemand.CanonicalAddonSelection;
import com.commerceos.inventory.domain.ReservationDemand.CanonicalConfiguredLine;
import com.commerceos.inventory.domain.ReservationDemand.CanonicalDirectLine;
import com.commerceos.inventory.domain.ReservationDemand.RawInventoryDemand;
import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.inventory.domain.ReservationTtlPolicy;
import com.commerceos.inventory.domain.StockLocation;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.inventory.domain.StockReservation;
import com.commerceos.inventory.domain.StockReservationGroup;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockLocationJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockReservationJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockReservationJdbcRepository.ReservationLineView;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Authoritative PostgreSQL stock reservation engine implementing {@link InventoryReservationPort}.
 *
 * <p>Enforces strict global lock rank ordering ({@code 1: stock_reservation_groups ->
 * 2: inventory_items (id ASC) -> 3: stock_reservations (inventory_id ASC)}), whole-reservation
 * idempotency with request-hash conflict checks, database {@code clock_timestamp()} expiry fences,
 * and atomic multi-item / component-SKU ledger mutations via {@link InventoryMutationService}.
 */
@Service
public class InventoryReservationService implements InventoryReservationPort {

    private static final String REFERENCE_TYPE_GROUP = "STOCK_RESERVATION_GROUP";

    private final StockReservationJdbcRepository reservationRepository;
    private final InventoryItemJdbcRepository itemRepository;
    private final StockLocationJdbcRepository locationRepository;
    private final InventoryMutationService mutationService;
    private final CatalogReadFacade catalogReadFacade;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MeterRegistry meterRegistry;

    public InventoryReservationService(
            StockReservationJdbcRepository reservationRepository,
            InventoryItemJdbcRepository itemRepository,
            StockLocationJdbcRepository locationRepository,
            InventoryMutationService mutationService,
            CatalogReadFacade catalogReadFacade,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.reservationRepository =
                Objects.requireNonNull(reservationRepository, "reservationRepository must not be null");
        this.itemRepository = Objects.requireNonNull(itemRepository, "itemRepository must not be null");
        this.locationRepository = Objects.requireNonNull(locationRepository, "locationRepository must not be null");
        this.mutationService = Objects.requireNonNull(mutationService, "mutationService must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    private record VariantLocationRequest(
            UUID variantId, UUID locationId, int quantity, UUID orderItemId, UUID orderItemAddonId, String pointer) {}

    private record PreparedReservationDemand(
            List<AggregatedDemandItem> aggregatedDemands,
            Map<UUID, InventoryItem> resolvedItemsById,
            String requestHash) {}

    private record ReserveLookupOrPlan(
            ReservationResult replayResult, Integer ttlMinutes, PreparedReservationDemand prepared) {}

    @Override
    public ReservationResult reserve(ReserveStockCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        ActorType actorType = command.actorType() == null ? ActorType.SYSTEM : command.actorType();
        List<FieldViolation> violations = new ArrayList<>();
        String cleanOpKey = normalizeRequiredScalar(
                command.operationKey(),
                "/operationKey",
                "Operation key",
                InventoryInputPolicy.MAX_OPERATION_KEY,
                violations);
        String cleanActorId = normalizeRequiredScalar(
                command.actorId() == null || command.actorId().isBlank() ? "system:inventory" : command.actorId(),
                "/actorId",
                "Actor ID",
                InventoryInputPolicy.MAX_ACTOR_ID,
                violations);
        String cleanReason = normalizeOptionalScalar(
                command.reason(), "/reason", "Reason", InventoryInputPolicy.MAX_REASON, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid stock reservation request.", violations);
        }

        String commandHash = preValidateAndHashCommand(command);
        ReserveLookupOrPlan resolution = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> lookupOrPlanReserve(tenantId, cleanOpKey, command, commandHash));
        if (resolution.replayResult() != null) {
            recordOutcomeCounter("reserve", "replay");
            return resolution.replayResult();
        }

        ReservationResult result = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> executeReserveTransaction(
                        tenantId,
                        cleanOpKey,
                        command.orderId(),
                        resolution.ttlMinutes(),
                        actorType,
                        cleanActorId,
                        cleanReason,
                        resolution.prepared()));

        recordOutcomeCounter("reserve", result.idempotentReplay() ? "replay" : "created");
        return result;
    }

    @Override
    public ReserveAndAllocateOutcome reserveAndAllocateDirectIfAvailable(ReserveStockCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        ActorType actorType = command.actorType() == null ? ActorType.SYSTEM : command.actorType();
        List<FieldViolation> violations = new ArrayList<>();
        String cleanOpKey = normalizeRequiredScalar(
                command.operationKey(),
                "/operationKey",
                "Operation key",
                InventoryInputPolicy.MAX_OPERATION_KEY,
                violations);
        String cleanActorId = normalizeRequiredScalar(
                command.actorId() == null || command.actorId().isBlank() ? "system:inventory" : command.actorId(),
                "/actorId",
                "Actor ID",
                InventoryInputPolicy.MAX_ACTOR_ID,
                violations);
        String cleanReason = normalizeOptionalScalar(
                command.reason(), "/reason", "Reason", InventoryInputPolicy.MAX_REASON, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid stock reservation request.", violations);
        }

        String commandHash = preValidateAndHashCommand(command);
        ReserveAndAllocateOutcome outcome = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> executeReserveAndAllocateDirectTransaction(
                        tenantId, cleanOpKey, command, commandHash, actorType, cleanActorId, cleanReason));
        if (outcome instanceof ReserveAndAllocateOutcome.Allocated allocated) {
            recordOutcomeCounter("reserve_direct", allocated.reservation().idempotentReplay() ? "replay" : "allocated");
        } else {
            recordOutcomeCounter("reserve_direct", "insufficient_stock");
        }
        return outcome;
    }

    @Override
    public void attachOrderToAllocatedGroup(
            UUID tenantId, UUID reservationGroupId, UUID orderId, UUID orderItemId, Instant updatedAt) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(reservationGroupId, "reservationGroupId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(orderItemId, "orderItemId must not be null");
        Instant ts = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            if (reservationRepository.attachOrderToAllocatedGroup(
                            tenantId, reservationGroupId, orderId, orderItemId, ts)
                    != 1) {
                throw CommerceOsException.conflict(
                        "Allocated reservation group is unavailable to bind to replacement order.");
            }
            return null;
        });
    }

    private ReserveLookupOrPlan lookupOrPlanReserve(
            UUID tenantId, String cleanOpKey, ReserveStockCommand command, String commandHash) {
        Optional<StockReservationGroup> existing = reservationRepository.findGroupByOperationKey(tenantId, cleanOpKey);
        if (existing.isPresent()) {
            StockReservationGroup group = existing.get();
            if (!group.requestHash().equals(commandHash)) {
                throw CommerceOsException.of(
                        ApiErrorCode.CONFLICT, "Operation key was already used with a different reservation payload.");
            }
            return new ReserveLookupOrPlan(buildResult(group, true), null, null);
        }
        int ttlMinutes = resolveEffectiveTtlMinutes(tenantId, command.ttlMinutesOverride());
        PreparedReservationDemand prepared = expandAndResolveDemands(tenantId, command, commandHash);
        return new ReserveLookupOrPlan(null, ttlMinutes, prepared);
    }

    @Override
    public ReservationResult release(ReleaseReservationCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        ActorType actorType = command.actorType() == null ? ActorType.SYSTEM : command.actorType();
        TargetSpec target = validateTarget(command.reservationId(), command.operationKey());
        String cleanActorId = validateActorId(command.actorId());
        String cleanReason = validateOptionalReason(command.reason());

        ReservationResult result = tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> executeReleaseTransaction(tenantId, target, actorType, cleanActorId, cleanReason));
        recordOutcomeCounter("release", "released");
        return result;
    }

    @Override
    public ReservationResult allocate(AllocateReservationCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        ActorType actorType = command.actorType() == null ? ActorType.SYSTEM : command.actorType();
        TargetSpec target = validateTarget(command.reservationId(), command.operationKey());
        String cleanActorId = validateActorId(command.actorId());
        String cleanReason = validateOptionalReason(command.reason());

        ReservationResult result = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> executeAllocateTransaction(
                        tenantId, target, command.orderId(), actorType, cleanActorId, cleanReason));
        recordOutcomeCounter("allocate", "allocated");
        return result;
    }

    @Override
    public LateCaptureAllocationOutcome recoverAndAllocateForLateCapture(LateCaptureAllocateCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID originalReservationId =
                Objects.requireNonNull(command.originalReservationId(), "originalReservationId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");
        ActorType actorType = command.actorType() == null ? ActorType.SYSTEM : command.actorType();
        String cleanActorId = validateActorId(command.actorId());
        String cleanReason = validateOptionalReason(command.reason());

        LateCaptureAllocationOutcome outcome = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> executeLateCaptureRecoveryTransaction(
                        tenantId, originalReservationId, orderId, actorType, cleanActorId, cleanReason));
        if (outcome instanceof LateCaptureAllocationOutcome.Allocated allocated) {
            recordOutcomeCounter(
                    "late_capture_allocate",
                    allocated.idempotentReplay()
                            ? "replay"
                            : (allocated.recoveredAfterExpiry() ? "recovered" : "allocated"));
        } else {
            recordOutcomeCounter("late_capture_allocate", "insufficient_stock");
        }
        return outcome;
    }

    @Override
    public DispatchAllocatedResult dispatchAllocated(DispatchAllocatedCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");
        UUID shipmentId = Objects.requireNonNull(command.shipmentId(), "shipmentId must not be null");
        UUID originLocationId = Objects.requireNonNull(command.originLocationId(), "originLocationId must not be null");
        if (command.lines() == null || command.lines().isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "At least one variant dispatch demand is required.",
                    List.of(new FieldViolation("/lines", "Dispatch lines cannot be empty.", "REQUIRED")));
        }
        ActorType actorType = command.actorType() == null ? ActorType.MERCHANT_USER : command.actorType();
        String cleanActorId = validateActorId(command.actorId());
        String cleanReason = validateOptionalReason(command.reason());

        Map<UUID, Integer> qtyByVariant = new LinkedHashMap<>();
        for (int i = 0; i < command.lines().size(); i++) {
            DispatchLineDemand demand = command.lines().get(i);
            if (demand == null || demand.variantId() == null) {
                throw CommerceOsException.validationFailed(
                        "Invalid dispatch variant line.",
                        List.of(new FieldViolation(
                                "/lines/" + i + "/variantId", "variantId is required.", "REQUIRED")));
            }
            if (demand.quantity() <= 0 || demand.quantity() > ReservationDemand.MAX_LINE_QUANTITY) {
                throw CommerceOsException.validationFailed(
                        "Invalid dispatch quantity.",
                        List.of(new FieldViolation(
                                "/lines/" + i + "/quantity",
                                "Quantity must be between 1 and " + ReservationDemand.MAX_LINE_QUANTITY + ".",
                                "OUT_OF_RANGE")));
            }
            qtyByVariant.merge(demand.variantId(), demand.quantity(), Math::addExact);
        }

        return tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> executeDispatchTransaction(
                        tenantId,
                        orderId,
                        shipmentId,
                        originLocationId,
                        command.stockReservationGroupId(),
                        actorType,
                        cleanActorId,
                        cleanReason,
                        qtyByVariant));
    }

    @Override
    public AllocatedCancellationReleaseResult releaseAllocatedForCancellation(
            AllocatedCancellationReleaseCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");
        UUID cancellationRequestId =
                Objects.requireNonNull(command.cancellationRequestId(), "cancellationRequestId must not be null");
        UUID groupId =
                Objects.requireNonNull(command.stockReservationGroupId(), "stockReservationGroupId must not be null");
        if (command.lines() == null || command.lines().isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "Cancelled order lines are required.",
                    List.of(new FieldViolation("/lines", "At least one cancelled line is required.", "REQUIRED")));
        }
        ActorType actorType = command.actorType() == null ? ActorType.SYSTEM : command.actorType();
        String actorId = validateActorId(command.actorId());
        String reason = validateOptionalReason(command.reason());
        return tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> executeAllocatedCancellationRelease(
                        tenantId,
                        orderId,
                        groupId,
                        cancellationRequestId,
                        actorType,
                        actorId,
                        reason,
                        command.lines()));
    }

    @Override
    public Optional<ReservationResult> findById(UUID tenantId, UUID reservationId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> reservationRepository
                        .findGroupById(tenantId, reservationId)
                        .map(group -> buildResult(group, false)));
    }

    @Override
    public Optional<ReservationResult> findByOperationKey(UUID tenantId, String operationKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(operationKey, "operationKey must not be null");
        String trimmed = operationKey.trim();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> reservationRepository
                        .findGroupByOperationKey(tenantId, trimmed)
                        .map(group -> buildResult(group, false)));
    }

    private ReservationResult executeReserveTransaction(
            UUID tenantId,
            String operationKey,
            UUID orderId,
            int ttlMinutes,
            ActorType actorType,
            String actorId,
            String reason,
            PreparedReservationDemand prepared) {
        StockReservationGroup ownedGroup =
                acquireOrReplayGroupLock(tenantId, operationKey, orderId, ttlMinutes, prepared.requestHash());
        if (ownedGroup.status() != ReservationStatus.ACTIVE
                || !reservationRepository
                        .findLineViewsByReservationId(tenantId, ownedGroup.id())
                        .isEmpty()) {
            if (!ownedGroup.requestHash().equals(prepared.requestHash())) {
                throw CommerceOsException.of(
                        ApiErrorCode.CONFLICT, "Operation key was already used with a different reservation payload.");
            }
            return buildResult(ownedGroup, true);
        }

        List<AggregatedDemandItem> demands = prepared.aggregatedDemands();
        List<StockMutationEntry> mutations = new ArrayList<>(demands.size());
        for (AggregatedDemandItem item : demands) {
            mutations.add(new StockMutationEntry(
                    item.inventoryId(),
                    StockMovementType.RESERVE,
                    0,
                    item.totalQuantity(),
                    0,
                    0,
                    REFERENCE_TYPE_GROUP,
                    ownedGroup.id(),
                    ReservationDemand.deriveMovementOperationKey(ownedGroup.id(), item.inventoryId(), "reserve"),
                    reason != null ? reason : "Stock held for reservation " + ownedGroup.id()));
        }

        mutationService.applyMutationsAtomically(tenantId, actorType, actorId, mutations);

        List<StockReservation> lines = new ArrayList<>(demands.size());
        for (AggregatedDemandItem item : demands) {
            lines.add(new StockReservation(
                    UUID.randomUUID(),
                    tenantId,
                    ownedGroup.id(),
                    orderId,
                    item.orderItemId(),
                    item.orderItemAddonId(),
                    item.inventoryId(),
                    item.totalQuantity(),
                    ReservationStatus.ACTIVE,
                    ownedGroup.expiresAt(),
                    ReservationDemand.deriveLineOperationKey(ownedGroup.id(), item.inventoryId()),
                    ownedGroup.createdAt(),
                    ownedGroup.updatedAt()));
        }
        reservationRepository.insertLines(tenantId, lines);
        verifyLocationsActiveUnderShareLock(tenantId, demands, prepared.resolvedItemsById());
        return buildResult(ownedGroup, false);
    }

    private ReserveAndAllocateOutcome executeReserveAndAllocateDirectTransaction(
            UUID tenantId,
            String operationKey,
            ReserveStockCommand command,
            String commandHash,
            ActorType actorType,
            String actorId,
            String reason) {
        Optional<StockReservationGroup> existing =
                reservationRepository.lockGroupByOperationKey(tenantId, operationKey);
        if (existing.isPresent()) {
            StockReservationGroup group = existing.get();
            if (!group.requestHash().equals(commandHash)) {
                throw CommerceOsException.of(
                        ApiErrorCode.CONFLICT, "Operation key was already used with a different reservation payload.");
            }
            if (group.status() == ReservationStatus.ALLOCATED) {
                return new ReserveAndAllocateOutcome.Allocated(buildResult(group, true));
            }
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Operation key already exists in non-allocated status " + group.status() + ".");
        }

        DirectDemandResolution resolution = expandDemandsForDirect(tenantId, command, commandHash);
        if (resolution.insufficientStock() != null) {
            return resolution.insufficientStock();
        }
        PreparedReservationDemand prepared = resolution.prepared();
        List<AggregatedDemandItem> demands = prepared.aggregatedDemands();
        ReserveAndAllocateOutcome.InsufficientStock stockShortfall = lockAndVerifyDirectAvailability(tenantId, demands);
        if (stockShortfall != null) {
            return stockShortfall;
        }

        int ttlMinutes = resolveEffectiveTtlMinutes(tenantId, command.ttlMinutesOverride());
        StockReservationGroup ownedGroup =
                acquireOrReplayGroupLock(tenantId, operationKey, command.orderId(), ttlMinutes, commandHash);
        List<StockMutationEntry> reserveMutations = new ArrayList<>(demands.size());
        List<StockReservation> lines = new ArrayList<>(demands.size());
        for (AggregatedDemandItem item : demands) {
            reserveMutations.add(new StockMutationEntry(
                    item.inventoryId(),
                    StockMovementType.RESERVE,
                    0,
                    item.totalQuantity(),
                    0,
                    0,
                    REFERENCE_TYPE_GROUP,
                    ownedGroup.id(),
                    ReservationDemand.deriveMovementOperationKey(ownedGroup.id(), item.inventoryId(), "reserve"),
                    reason != null ? reason : "Replacement stock held for reservation " + ownedGroup.id()));
            lines.add(new StockReservation(
                    UUID.randomUUID(),
                    tenantId,
                    ownedGroup.id(),
                    command.orderId(),
                    item.orderItemId(),
                    item.orderItemAddonId(),
                    item.inventoryId(),
                    item.totalQuantity(),
                    ReservationStatus.ACTIVE,
                    ownedGroup.expiresAt(),
                    ReservationDemand.deriveLineOperationKey(ownedGroup.id(), item.inventoryId()),
                    ownedGroup.createdAt(),
                    ownedGroup.updatedAt()));
        }
        mutationService.applyMutationsAtomically(tenantId, actorType, actorId, reserveMutations);
        reservationRepository.insertLines(tenantId, lines);
        verifyLocationsActiveUnderShareLock(tenantId, demands, prepared.resolvedItemsById());
        List<StockReservation> lockedLines =
                reservationRepository.lockLinesByReservationIdAscending(tenantId, ownedGroup.id());
        ReservationResult allocated = allocateActiveLockedGroup(
                tenantId,
                ownedGroup,
                lockedLines,
                command.orderId(),
                actorType,
                actorId,
                reason != null ? reason : "Replacement stock allocated for order " + command.orderId(),
                ownedGroup.createdAt());
        return new ReserveAndAllocateOutcome.Allocated(allocated);
    }

    private ReserveAndAllocateOutcome.InsufficientStock lockAndVerifyDirectAvailability(
            UUID tenantId, List<AggregatedDemandItem> demands) {
        Map<UUID, Integer> requiredByInventoryId = new LinkedHashMap<>();
        Map<UUID, UUID> variantByInventoryId = new LinkedHashMap<>();
        for (AggregatedDemandItem item : demands) {
            requiredByInventoryId.merge(item.inventoryId(), item.totalQuantity(), Math::addExact);
            variantByInventoryId.putIfAbsent(item.inventoryId(), item.variantId());
        }
        List<UUID> sortedInventoryIds = List.copyOf(new TreeSet<>(requiredByInventoryId.keySet()));
        Map<UUID, InventoryItem> lockedById = new LinkedHashMap<>();
        for (InventoryItem locked : itemRepository.lockByIdsAscending(tenantId, sortedInventoryIds)) {
            lockedById.put(locked.id(), locked);
        }
        for (UUID invId : sortedInventoryIds) {
            InventoryItem locked = lockedById.get(invId);
            int required = requiredByInventoryId.get(invId);
            UUID variantId = variantByInventoryId.get(invId);
            if (locked == null || locked.available() < required) {
                return new ReserveAndAllocateOutcome.InsufficientStock(
                        invId, variantId, "Insufficient available inventory for variant " + variantId + ".");
            }
        }
        return null;
    }

    private StockReservationGroup acquireOrReplayGroupLock(
            UUID tenantId, String operationKey, UUID orderId, int ttlMinutes, String requestHash) {
        for (int attempt = 0; attempt < 3; attempt++) {
            Optional<StockReservationGroup> lockedExisting =
                    reservationRepository.lockGroupByOperationKey(tenantId, operationKey);
            if (lockedExisting.isPresent()) {
                return lockedExisting.get();
            }
            Instant dbNow = reservationRepository.fetchDatabaseClockTimestamp();
            Instant expiresAt = dbNow.plus(Duration.ofMinutes(ttlMinutes));
            StockReservationGroup candidate = new StockReservationGroup(
                    UUID.randomUUID(),
                    tenantId,
                    operationKey,
                    requestHash,
                    orderId,
                    ReservationStatus.ACTIVE,
                    expiresAt,
                    null,
                    dbNow,
                    dbNow);
            Optional<StockReservationGroup> inserted = reservationRepository.insertGroupIfAbsent(candidate);
            if (inserted.isPresent()) {
                return inserted.get();
            }
            Optional<StockReservationGroup> racedWinner =
                    reservationRepository.lockGroupByOperationKey(tenantId, operationKey);
            if (racedWinner.isPresent()) {
                return racedWinner.get();
            }
        }
        throw CommerceOsException.of(
                ApiErrorCode.CONFLICT, "Concurrent reservation idempotency contention could not be resolved.");
    }

    private void verifyLocationsActiveUnderShareLock(
            UUID tenantId, List<AggregatedDemandItem> demands, Map<UUID, InventoryItem> resolvedItemsById) {
        Set<String> sortedLocationIds = new TreeSet<>();
        for (AggregatedDemandItem item : demands) {
            InventoryItem inv = resolvedItemsById.get(item.inventoryId());
            if (inv != null) {
                sortedLocationIds.add(inv.locationId().toString());
            }
        }
        for (String locIdText : sortedLocationIds) {
            UUID locId = UUID.fromString(locIdText);
            if (locationRepository.lockActiveByIdForShare(tenantId, locId).isEmpty()) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Stock location " + locId + " is inactive or no longer eligible for reservation.");
            }
        }
    }

    private ReservationResult executeReleaseTransaction(
            UUID tenantId, TargetSpec target, ActorType actorType, String actorId, String reason) {
        StockReservationGroup group = lockGroupByTarget(tenantId, target);
        if (group.status() != ReservationStatus.ACTIVE) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Reservation " + group.id() + " cannot be released from status " + group.status() + ".");
        }
        List<StockReservation> lines = reservationRepository.lockLinesByReservationIdAscending(tenantId, group.id());
        if (lines.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Reservation " + group.id() + " has no active lines.");
        }

        List<StockMutationEntry> entries = new ArrayList<>(lines.size());
        for (StockReservation line : lines) {
            entries.add(new StockMutationEntry(
                    line.inventoryId(),
                    StockMovementType.RESERVE_RELEASE,
                    0,
                    -line.quantity(),
                    0,
                    0,
                    REFERENCE_TYPE_GROUP,
                    group.id(),
                    ReservationDemand.deriveMovementOperationKey(group.id(), line.inventoryId(), "release"),
                    reason != null ? reason : "Reservation hold released"));
        }

        mutationService.applyMutationsAtomically(tenantId, actorType, actorId, entries);
        Instant dbNow = reservationRepository.fetchDatabaseClockTimestamp();
        int updatedGroup = reservationRepository.updateGroupStatus(
                tenantId, group.id(), ReservationStatus.ACTIVE, ReservationStatus.RELEASED, null, dbNow, dbNow);
        int updatedLines = reservationRepository.updateLinesStatusByReservationId(
                tenantId, group.id(), ReservationStatus.ACTIVE, ReservationStatus.RELEASED, null, dbNow);
        if (updatedGroup != 1 || updatedLines != lines.size()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Concurrent reservation state change prevented release.");
        }
        StockReservationGroup finalized = reservationRepository
                .findGroupById(tenantId, group.id())
                .orElseThrow(() -> CommerceOsException.notFound("Reservation was not found."));
        return buildResult(finalized, false);
    }

    private ReservationResult executeAllocateTransaction(
            UUID tenantId, TargetSpec target, UUID orderId, ActorType actorType, String actorId, String reason) {
        StockReservationGroup group = lockGroupByTarget(tenantId, target);
        if (group.status() != ReservationStatus.ACTIVE) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Reservation " + group.id() + " cannot be allocated from status " + group.status() + ".");
        }
        if (group.orderId() != null && orderId != null && !group.orderId().equals(orderId)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Reservation " + group.id() + " is already bound to a different order.");
        }

        List<StockReservation> lines = reservationRepository.lockLinesByReservationIdAscending(tenantId, group.id());
        if (lines.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Reservation " + group.id() + " has no active lines.");
        }

        // Lock Rank 2 (inventory_items) before inspecting PostgreSQL clock_timestamp() so any wait across
        // an expiry boundary is immediately caught after lock acquisition without mutating stock balances.
        List<UUID> sortedInventoryIds =
                lines.stream().map(StockReservation::inventoryId).distinct().toList();
        itemRepository.lockByIdsAscending(tenantId, sortedInventoryIds);

        Instant dbNow = reservationRepository.fetchDatabaseClockTimestamp();
        if (!dbNow.isBefore(group.expiresAt())) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Reservation " + group.id() + " has expired and cannot be allocated.");
        }

        return allocateActiveLockedGroup(tenantId, group, lines, orderId, actorType, actorId, reason, dbNow);
    }

    private ReservationResult allocateActiveLockedGroup(
            UUID tenantId,
            StockReservationGroup group,
            List<StockReservation> lines,
            UUID orderId,
            ActorType actorType,
            String actorId,
            String reason,
            Instant dbNow) {
        List<StockMutationEntry> entries = new ArrayList<>(lines.size());
        for (StockReservation line : lines) {
            entries.add(new StockMutationEntry(
                    line.inventoryId(),
                    StockMovementType.ALLOCATE,
                    0,
                    -line.quantity(),
                    line.quantity(),
                    0,
                    REFERENCE_TYPE_GROUP,
                    group.id(),
                    ReservationDemand.deriveMovementOperationKey(group.id(), line.inventoryId(), "allocate"),
                    reason != null ? reason : "Reservation hold allocated to order"));
        }

        mutationService.applyMutationsAtomically(tenantId, actorType, actorId, entries);
        int updatedGroup = reservationRepository.updateGroupStatus(
                tenantId, group.id(), ReservationStatus.ACTIVE, ReservationStatus.ALLOCATED, orderId, dbNow, dbNow);
        int updatedLines = reservationRepository.updateLinesStatusByReservationId(
                tenantId, group.id(), ReservationStatus.ACTIVE, ReservationStatus.ALLOCATED, orderId, dbNow);
        if (updatedGroup != 1 || updatedLines != lines.size()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Concurrent reservation state change prevented allocation.");
        }
        StockReservationGroup finalized = reservationRepository
                .findGroupById(tenantId, group.id())
                .orElseThrow(() -> CommerceOsException.notFound("Reservation was not found."));
        return buildResult(finalized, false);
    }

    private DispatchAllocatedResult executeDispatchTransaction(
            UUID tenantId,
            UUID orderId,
            UUID shipmentId,
            UUID originLocationId,
            UUID stockReservationGroupId,
            ActorType actorType,
            String actorId,
            String reason,
            Map<UUID, Integer> qtyByVariant) {
        verifyReservationGroupAllocated(tenantId, orderId, stockReservationGroupId);
        Map<UUID, Integer> requiredByInventoryId =
                resolveDispatchInventoryQuantities(tenantId, originLocationId, qtyByVariant);
        List<UUID> sortedInventoryIds = List.copyOf(new TreeSet<>(requiredByInventoryId.keySet()));
        List<InventoryItem> lockedItems = itemRepository.lockByIdsAscending(tenantId, sortedInventoryIds);
        if (lockedItems.size() != sortedInventoryIds.size()) {
            throw CommerceOsException.of(
                    ApiErrorCode.STOCK_UNAVAILABLE, "Required inventory records could not be locked for dispatch.");
        }

        String effectiveReason =
                reason != null ? reason : "Allocated stock deducted for shipment dispatch " + shipmentId;
        List<StockMutationEntry> dispatchMutations =
                buildDispatchMutations(shipmentId, effectiveReason, requiredByInventoryId, lockedItems);
        List<DispatchAllocatedLineResult> lineResults = lockedItems.stream()
                .map(locked -> new DispatchAllocatedLineResult(
                        locked.id(), locked.variantId(), requiredByInventoryId.get(locked.id())))
                .toList();

        mutationService.applyMutationsAtomically(tenantId, actorType, actorId, dispatchMutations);
        recordOutcomeCounter("dispatch_allocated", "dispatched");
        return new DispatchAllocatedResult(shipmentId, List.copyOf(lineResults));
    }

    private AllocatedCancellationReleaseResult executeAllocatedCancellationRelease(
            UUID tenantId,
            UUID orderId,
            UUID groupId,
            UUID cancellationRequestId,
            ActorType actorType,
            String actorId,
            String reason,
            List<AllocatedCancellationLine> cancellationLines) {
        StockReservationGroup group = reservationRepository
                .lockGroupById(tenantId, groupId)
                .orElseThrow(() -> CommerceOsException.notFound("Order stock reservation group was not found."));
        if (!orderId.equals(group.orderId()) || group.status() != ReservationStatus.ALLOCATED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Order inventory allocation is not eligible for cancellation release.");
        }
        Map<UUID, AllocatedCancellationLine> requestedByItem = validateCancellationLines(cancellationLines);
        List<StockReservation> reservations =
                reservationRepository.lockLinesByReservationIdAscending(tenantId, groupId);
        CancellationReleasePlan plan = buildCancellationReleasePlan(reservations, requestedByItem);
        Map<UUID, Integer> releaseByInventory = plan.releaseByInventory();
        Map<UUID, Integer> reductionByReservationLine = plan.reductionByReservationLine();
        if (reductionByReservationLine.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "No allocated inventory commitment matches the cancelled order lines.");
        }
        List<UUID> ids = List.copyOf(new java.util.TreeSet<>(releaseByInventory.keySet()));
        List<InventoryItem> locked = itemRepository.lockByIdsAscending(tenantId, ids);
        if (locked.size() != ids.size()) {
            throw CommerceOsException.of(ApiErrorCode.STOCK_UNAVAILABLE, "Allocated inventory record was not found.");
        }
        List<StockMutationEntry> mutations =
                buildCancellationReleaseMutations(locked, releaseByInventory, cancellationRequestId, reason);
        mutationService.applyMutationsAtomically(tenantId, actorType, actorId, mutations);
        Instant now = reservationRepository.fetchDatabaseClockTimestamp();
        boolean complete = isFullyReleased(reservations, reductionByReservationLine);
        persistCancellationRelease(tenantId, groupId, reservations, reductionByReservationLine, now, complete);
        List<DispatchAllocatedLineResult> released = locked.stream()
                .map(item ->
                        new DispatchAllocatedLineResult(item.id(), item.variantId(), releaseByInventory.get(item.id())))
                .toList();
        return new AllocatedCancellationReleaseResult(cancellationRequestId, complete, released);
    }

    private static Map<UUID, AllocatedCancellationLine> validateCancellationLines(
            List<AllocatedCancellationLine> lines) {
        Map<UUID, AllocatedCancellationLine> byItem = new LinkedHashMap<>();
        for (AllocatedCancellationLine line : lines) {
            if (line == null
                    || line.orderItemId() == null
                    || line.cancelledQuantity() <= 0
                    || line.orderedQuantity() <= 0
                    || line.cancelledQuantity() > line.orderedQuantity()
                    || byItem.putIfAbsent(line.orderItemId(), line) != null) {
                throw CommerceOsException.validationFailed(
                        "Invalid allocated cancellation release request.",
                        List.of(new FieldViolation(
                                "/lines", "Cancelled lines must be unique with valid quantities.", "INVALID")));
            }
        }
        return byItem;
    }

    private static CancellationReleasePlan buildCancellationReleasePlan(
            List<StockReservation> reservations, Map<UUID, AllocatedCancellationLine> requestedByItem) {
        Map<UUID, Integer> byInventory = new LinkedHashMap<>();
        Map<UUID, Integer> byLine = new LinkedHashMap<>();
        for (StockReservation reservation : reservations) {
            AllocatedCancellationLine cancellation = requestedByItem.get(reservation.orderItemId());
            if (cancellation != null) {
                int qty = proportionalReleaseQuantity(reservation, cancellation);
                byInventory.merge(reservation.inventoryId(), qty, Math::addExact);
                byLine.put(reservation.id(), qty);
            }
        }
        if (byLine.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "No allocated inventory commitment matches the cancelled order lines.");
        }
        return new CancellationReleasePlan(byInventory, byLine);
    }

    private static int proportionalReleaseQuantity(
            StockReservation reservation, AllocatedCancellationLine cancellation) {
        long scaled = Math.multiplyExact((long) reservation.quantity(), (long) cancellation.cancelledQuantity());
        if (scaled % cancellation.orderedQuantity() != 0L) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Cancellation quantity cannot be represented by the committed inventory allocation.");
        }
        int quantity = Math.toIntExact(scaled / cancellation.orderedQuantity());
        if (quantity <= 0 || quantity > reservation.quantity()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Cancellation release exceeds allocated inventory.");
        }
        return quantity;
    }

    private static List<StockMutationEntry> buildCancellationReleaseMutations(
            List<InventoryItem> items, Map<UUID, Integer> quantities, UUID requestId, String reason) {
        List<StockMutationEntry> mutations = new ArrayList<>();
        for (InventoryItem item : items) {
            int quantity = quantities.get(item.id());
            if (item.balance().allocated() < quantity) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Allocated balance no longer covers the cancelled quantity.");
            }
            mutations.add(new StockMutationEntry(
                    item.id(),
                    StockMovementType.ALLOCATE_RELEASE,
                    0,
                    0,
                    -quantity,
                    0,
                    "CANCELLATION_REQUEST",
                    requestId,
                    "cancel:" + requestId + ":" + item.id(),
                    reason != null ? reason : "Allocated stock released for order cancellation"));
        }
        return mutations;
    }

    private static boolean isFullyReleased(List<StockReservation> reservations, Map<UUID, Integer> reductions) {
        return reductions.size() == reservations.size()
                && reductions.entrySet().stream()
                        .allMatch(entry -> reservations.stream()
                                        .filter(reservation -> reservation.id().equals(entry.getKey()))
                                        .findFirst()
                                        .orElseThrow()
                                        .quantity()
                                == entry.getValue());
    }

    private void persistCancellationRelease(
            UUID tenantId,
            UUID groupId,
            List<StockReservation> reservations,
            Map<UUID, Integer> reductions,
            Instant now,
            boolean complete) {
        if (complete) {
            int lineCount = reservationRepository.markAllocatedLinesReleased(tenantId, groupId, now);
            int groupCount = reservationRepository.updateGroupStatus(
                    tenantId, groupId, ReservationStatus.ALLOCATED, ReservationStatus.RELEASED, null, now, now);
            if (lineCount != reservations.size() || groupCount != 1) {
                throw CommerceOsException.conflict("Concurrent inventory release prevented cancellation.");
            }
            return;
        }
        for (Map.Entry<UUID, Integer> entry : reductions.entrySet()) {
            if (reservationRepository.reduceAllocatedLineQuantity(tenantId, entry.getKey(), entry.getValue(), now)
                    != 1) {
                throw CommerceOsException.conflict("Concurrent allocation update prevented cancellation.");
            }
        }
    }

    private record CancellationReleasePlan(
            Map<UUID, Integer> releaseByInventory, Map<UUID, Integer> reductionByReservationLine) {}

    private void verifyReservationGroupAllocated(UUID tenantId, UUID orderId, UUID stockReservationGroupId) {
        if (stockReservationGroupId == null) {
            return;
        }
        StockReservationGroup group = reservationRepository
                .lockGroupById(tenantId, stockReservationGroupId)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.STOCK_UNAVAILABLE, "Order stock reservation group was not found."));
        if (group.orderId() != null && !orderId.equals(group.orderId())) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Stock reservation belongs to a different order.");
        }
        if (group.status() != ReservationStatus.ALLOCATED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Order stock reservation must be ALLOCATED before dispatch (was " + group.status() + ").");
        }
    }

    private Map<UUID, Integer> resolveDispatchInventoryQuantities(
            UUID tenantId, UUID originLocationId, Map<UUID, Integer> qtyByVariant) {
        List<UUID> variantIds = List.copyOf(qtyByVariant.keySet());
        List<InventoryItem> matchedItems =
                itemRepository.findByVariantIdsAndLocation(tenantId, variantIds, originLocationId);
        Map<UUID, InventoryItem> itemByVariantId = new LinkedHashMap<>();
        for (InventoryItem item : matchedItems) {
            itemByVariantId.put(item.variantId(), item);
        }
        Map<UUID, Integer> requiredByInventoryId = new LinkedHashMap<>();
        for (Map.Entry<UUID, Integer> entry : qtyByVariant.entrySet()) {
            InventoryItem item = itemByVariantId.get(entry.getKey());
            if (item == null) {
                throw CommerceOsException.of(
                        ApiErrorCode.STOCK_UNAVAILABLE,
                        "No inventory record found at origin location for variant " + entry.getKey() + ".");
            }
            requiredByInventoryId.merge(item.id(), entry.getValue(), Math::addExact);
        }
        return requiredByInventoryId;
    }

    private static List<StockMutationEntry> buildDispatchMutations(
            UUID shipmentId,
            String effectiveReason,
            Map<UUID, Integer> requiredByInventoryId,
            List<InventoryItem> lockedItems) {
        List<StockMutationEntry> dispatchMutations = new ArrayList<>(lockedItems.size());
        for (InventoryItem locked : lockedItems) {
            int requiredQty = requiredByInventoryId.get(locked.id());
            if (locked.balance().allocated() < requiredQty || locked.balance().onHand() < requiredQty) {
                throw CommerceOsException.of(
                        ApiErrorCode.STOCK_UNAVAILABLE,
                        "Insufficient allocated stock on hand for inventory item " + locked.id() + ".");
            }
            dispatchMutations.add(new StockMutationEntry(
                    locked.id(),
                    StockMovementType.DISPATCH,
                    -requiredQty,
                    0,
                    -requiredQty,
                    0,
                    "SHIPMENT",
                    shipmentId,
                    "dispatch:" + shipmentId + ":" + locked.id(),
                    effectiveReason));
        }
        return dispatchMutations;
    }

    private LateCaptureAllocationOutcome executeLateCaptureRecoveryTransaction(
            UUID tenantId,
            UUID originalReservationId,
            UUID orderId,
            ActorType actorType,
            String actorId,
            String reason) {
        StockReservationGroup originalGroup = reservationRepository
                .lockGroupById(tenantId, originalReservationId)
                .orElseThrow(() -> CommerceOsException.notFound("Stock reservation was not found."));
        if (originalGroup.orderId() != null && !originalGroup.orderId().equals(orderId)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Reservation " + originalGroup.id() + " belongs to a different order.");
        }
        if (originalGroup.status() == ReservationStatus.ALLOCATED) {
            return new LateCaptureAllocationOutcome.Allocated(originalGroup.id(), false, true);
        }

        String recoveryOpKey = "late-capture-recovery:" + orderId;
        Optional<StockReservationGroup> existingRecovered =
                reservationRepository.lockGroupByOperationKey(tenantId, recoveryOpKey);
        if (existingRecovered.isPresent()) {
            StockReservationGroup recovered = existingRecovered.get();
            if (recovered.status() == ReservationStatus.ALLOCATED && orderId.equals(recovered.orderId())) {
                return new LateCaptureAllocationOutcome.Allocated(recovered.id(), true, true);
            }
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Conflicting recovery reservation state for order " + orderId + ".");
        }

        List<ReservationLineView> views =
                reservationRepository.findLineViewsByReservationId(tenantId, originalGroup.id());
        if (views.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Reservation " + originalGroup.id() + " has no lines.");
        }

        // Preserve exact historical inventory_id mapping even if catalog variants or locations changed later.
        LateCaptureDemandSummary demands = lockAndVerifyLateCaptureDemands(tenantId, views);
        if (demands.missingInventoryError() != null) {
            return demands.missingInventoryError();
        }

        Instant dbNow = reservationRepository.fetchDatabaseClockTimestamp();
        if (originalGroup.status() == ReservationStatus.ACTIVE) {
            List<StockReservation> lines =
                    reservationRepository.lockLinesByReservationIdAscending(tenantId, originalGroup.id());
            boolean recoveredAfterExpiry = !dbNow.isBefore(originalGroup.expiresAt());
            allocateActiveLockedGroup(tenantId, originalGroup, lines, orderId, actorType, actorId, reason, dbNow);
            return new LateCaptureAllocationOutcome.Allocated(originalGroup.id(), recoveredAfterExpiry, false);
        }
        if (originalGroup.status() != ReservationStatus.EXPIRED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Stock reservation in status " + originalGroup.status() + " cannot be recovered.");
        }

        return recoverExpiredLinesAtomically(
                tenantId, originalGroup, views, demands, recoveryOpKey, orderId, actorType, actorId, reason, dbNow);
    }

    private LateCaptureDemandSummary lockAndVerifyLateCaptureDemands(UUID tenantId, List<ReservationLineView> views) {
        Map<UUID, Integer> requiredByInventoryId = new LinkedHashMap<>();
        Map<UUID, UUID> variantByInventoryId = new LinkedHashMap<>();
        for (ReservationLineView view : views) {
            UUID invId = view.reservation().inventoryId();
            requiredByInventoryId.merge(invId, view.reservation().quantity(), Integer::sum);
            variantByInventoryId.putIfAbsent(invId, view.variantId());
        }
        List<UUID> sortedInventoryIds = List.copyOf(new TreeSet<>(requiredByInventoryId.keySet()));
        Map<UUID, InventoryItem> itemById = new LinkedHashMap<>();
        for (InventoryItem item : itemRepository.lockByIdsAscending(tenantId, sortedInventoryIds)) {
            itemById.put(item.id(), item);
        }
        for (UUID invId : sortedInventoryIds) {
            if (!itemById.containsKey(invId)) {
                return new LateCaptureDemandSummary(
                        sortedInventoryIds,
                        requiredByInventoryId,
                        variantByInventoryId,
                        itemById,
                        new LateCaptureAllocationOutcome.InsufficientStock(
                                invId,
                                variantByInventoryId.get(invId),
                                "Inventory record for original order line no longer exists."));
            }
        }
        return new LateCaptureDemandSummary(
                sortedInventoryIds, requiredByInventoryId, variantByInventoryId, itemById, null);
    }

    private LateCaptureAllocationOutcome recoverExpiredLinesAtomically(
            UUID tenantId,
            StockReservationGroup originalGroup,
            List<ReservationLineView> views,
            LateCaptureDemandSummary demands,
            String recoveryOpKey,
            UUID orderId,
            ActorType actorType,
            String actorId,
            String reason,
            Instant dbNow) {
        for (UUID invId : demands.sortedInventoryIds()) {
            InventoryItem item = demands.itemById().get(invId);
            int required = demands.requiredByInventoryId().get(invId);
            if (item.available() < required) {
                return new LateCaptureAllocationOutcome.InsufficientStock(
                        invId,
                        demands.variantByInventoryId().get(invId),
                        "Insufficient available inventory for late-capture recovery.");
            }
        }

        UUID recoveredGroupId = UUID.randomUUID();
        Instant recoveredExpiresAt =
                originalGroup.expiresAt().isAfter(dbNow) ? originalGroup.expiresAt() : dbNow.plusSeconds(60);
        StockReservationGroup recoveredGroup = reservationRepository
                .insertGroupIfAbsent(new StockReservationGroup(
                        recoveredGroupId,
                        tenantId,
                        recoveryOpKey,
                        originalGroup.requestHash(),
                        orderId,
                        ReservationStatus.ALLOCATED,
                        recoveredExpiresAt,
                        dbNow,
                        dbNow,
                        dbNow))
                .orElseThrow(() -> new IllegalStateException("Concurrent creation of recovery group " + orderId));

        String effectiveReason =
                reason != null ? reason : "ADR-011 late-capture inventory recovery for order " + orderId;
        List<StockMutationEntry> reserveMutations =
                new ArrayList<>(demands.sortedInventoryIds().size());
        List<StockMutationEntry> allocateMutations =
                new ArrayList<>(demands.sortedInventoryIds().size());
        for (UUID invId : demands.sortedInventoryIds()) {
            int qty = demands.requiredByInventoryId().get(invId);
            reserveMutations.add(new StockMutationEntry(
                    invId,
                    StockMovementType.RESERVE,
                    0,
                    qty,
                    0,
                    0,
                    REFERENCE_TYPE_GROUP,
                    recoveredGroup.id(),
                    ReservationDemand.deriveMovementOperationKey(recoveredGroup.id(), invId, "recover-reserve"),
                    effectiveReason));
            allocateMutations.add(new StockMutationEntry(
                    invId,
                    StockMovementType.ALLOCATE,
                    0,
                    -qty,
                    qty,
                    0,
                    REFERENCE_TYPE_GROUP,
                    recoveredGroup.id(),
                    ReservationDemand.deriveMovementOperationKey(recoveredGroup.id(), invId, "recover-allocate"),
                    effectiveReason));
        }
        mutationService.applyMutationsAtomically(tenantId, actorType, actorId, reserveMutations);
        mutationService.applyMutationsAtomically(tenantId, actorType, actorId, allocateMutations);

        List<StockReservation> recoveredLines = new ArrayList<>(views.size());
        for (ReservationLineView view : views) {
            StockReservation orig = view.reservation();
            recoveredLines.add(new StockReservation(
                    UUID.randomUUID(),
                    tenantId,
                    recoveredGroup.id(),
                    orderId,
                    orig.orderItemId(),
                    orig.orderItemAddonId(),
                    orig.inventoryId(),
                    orig.quantity(),
                    ReservationStatus.ALLOCATED,
                    recoveredExpiresAt,
                    recoveredGroup.id() + ":" + orig.id(),
                    dbNow,
                    dbNow));
        }
        reservationRepository.insertLines(tenantId, recoveredLines);
        return new LateCaptureAllocationOutcome.Allocated(recoveredGroup.id(), true, false);
    }

    private record LateCaptureDemandSummary(
            List<UUID> sortedInventoryIds,
            Map<UUID, Integer> requiredByInventoryId,
            Map<UUID, UUID> variantByInventoryId,
            Map<UUID, InventoryItem> itemById,
            LateCaptureAllocationOutcome.InsufficientStock missingInventoryError) {}

    private String preValidateAndHashCommand(ReserveStockCommand command) {
        List<ReservationLineInput> rawLines = command.lines() == null ? List.of() : command.lines();
        List<ReservationConfiguredLineInput> rawConfigured =
                command.configuredLines() == null ? List.of() : command.configuredLines();
        if (rawLines.isEmpty() && rawConfigured.isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "At least one reservation line or configured line is required.",
                    List.of(new FieldViolation("/lines", "At least one line must be provided.", "REQUIRED")));
        }

        List<CanonicalDirectLine> directKeys = new ArrayList<>(rawLines.size());
        for (int i = 0; i < rawLines.size(); i++) {
            directKeys.add(toCanonicalDirectLine(rawLines.get(i), command.locationId(), "/lines/" + i));
        }

        List<CanonicalConfiguredLine> configuredKeys = new ArrayList<>(rawConfigured.size());
        for (int i = 0; i < rawConfigured.size(); i++) {
            configuredKeys.add(
                    toCanonicalConfiguredLine(rawConfigured.get(i), command.locationId(), "/configuredLines/" + i));
        }
        return ReservationDemand.computeCanonicalCommandHash(command.orderId(), directKeys, configuredKeys);
    }

    private static CanonicalDirectLine toCanonicalDirectLine(
            ReservationLineInput line, UUID defaultLocationId, String ptr) {
        if (line == null || line.variantId() == null) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock reservation line.",
                    List.of(new FieldViolation(ptr + "/variantId", "Variant ID is required.", "REQUIRED")));
        }
        if (line.quantity() <= 0 || line.quantity() > ReservationDemand.MAX_LINE_QUANTITY) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock reservation quantity.",
                    List.of(new FieldViolation(
                            ptr + "/quantity", "Quantity must be between 1 and 1000000.", "OUT_OF_RANGE")));
        }
        if (line.orderItemAddonId() != null && line.orderItemId() == null) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock reservation line correlation.",
                    List.of(new FieldViolation(
                            ptr + "/orderItemId",
                            "orderItemId is required when orderItemAddonId is supplied.",
                            "INVALID_CORRELATION")));
        }
        UUID effectiveLoc = line.locationId() != null ? line.locationId() : defaultLocationId;
        return new CanonicalDirectLine(
                line.variantId(), effectiveLoc, line.quantity(), line.orderItemId(), line.orderItemAddonId());
    }

    private static CanonicalConfiguredLine toCanonicalConfiguredLine(
            ReservationConfiguredLineInput cfgLine, UUID defaultLocationId, String ptr) {
        if (cfgLine == null || cfgLine.productId() == null || cfgLine.variantId() == null) {
            throw CommerceOsException.validationFailed(
                    "Invalid configured reservation line.",
                    List.of(new FieldViolation(ptr, "productId and variantId are required.", "REQUIRED")));
        }
        if (cfgLine.quantity() <= 0 || cfgLine.quantity() > ReservationDemand.MAX_LINE_QUANTITY) {
            throw CommerceOsException.validationFailed(
                    "Invalid configured reservation quantity.",
                    List.of(new FieldViolation(
                            ptr + "/quantity", "Quantity must be between 1 and 1000000.", "OUT_OF_RANGE")));
        }
        List<AddonSelectionInput> rawSelections =
                cfgLine.addonSelections() == null ? List.of() : cfgLine.addonSelections();
        List<CanonicalAddonSelection> canonicalSelections = new ArrayList<>(rawSelections.size());
        for (int j = 0; j < rawSelections.size(); j++) {
            AddonSelectionInput sel = rawSelections.get(j);
            if (sel == null || sel.addonId() == null) {
                throw CommerceOsException.validationFailed(
                        "Invalid configured add-on selection.",
                        List.of(new FieldViolation(
                                ptr + "/addonSelections/" + j + "/addonId", "Add-on ID is required.", "REQUIRED")));
            }
            canonicalSelections.add(new CanonicalAddonSelection(sel.addonId(), sel.inputValue()));
        }
        UUID effectiveLoc = cfgLine.locationId() != null ? cfgLine.locationId() : defaultLocationId;
        return new CanonicalConfiguredLine(
                cfgLine.productId(),
                cfgLine.variantId(),
                effectiveLoc,
                cfgLine.quantity(),
                cfgLine.requirePublishedProduct(),
                cfgLine.orderItemId(),
                canonicalSelections);
    }

    private record DirectDemandResolution(
            PreparedReservationDemand prepared, ReserveAndAllocateOutcome.InsufficientStock insufficientStock) {}

    private DirectDemandResolution expandDemandsForDirect(
            UUID tenantId, ReserveStockCommand command, String commandHash) {
        List<VariantLocationRequest> expandedRequests = collectAndValidateVariantRequests(tenantId, command);
        return resolveInventoryOrUnavailable(tenantId, commandHash, expandedRequests);
    }

    private PreparedReservationDemand expandAndResolveDemands(
            UUID tenantId, ReserveStockCommand command, String commandHash) {
        List<VariantLocationRequest> expandedRequests = collectAndValidateVariantRequests(tenantId, command);
        return resolveInventoryAndHash(tenantId, commandHash, expandedRequests);
    }

    private List<VariantLocationRequest> collectAndValidateVariantRequests(UUID tenantId, ReserveStockCommand command) {
        List<ReservationLineInput> rawLines = command.lines() == null ? List.of() : command.lines();
        List<ReservationConfiguredLineInput> rawConfigured =
                command.configuredLines() == null ? List.of() : command.configuredLines();

        UUID defaultLocationId =
                resolveDefaultLocationIfNeeded(tenantId, command.locationId(), rawLines, rawConfigured);
        List<VariantLocationRequest> expandedRequests = new ArrayList<>();
        Set<UUID> variantIdsToVerify = new LinkedHashSet<>();

        for (int i = 0; i < rawLines.size(); i++) {
            ReservationLineInput line = rawLines.get(i);
            UUID locId = line.locationId() != null ? line.locationId() : defaultLocationId;
            variantIdsToVerify.add(line.variantId());
            expandedRequests.add(new VariantLocationRequest(
                    line.variantId(),
                    locId,
                    line.quantity(),
                    line.orderItemId(),
                    line.orderItemAddonId(),
                    "/lines/" + i));
        }

        for (int i = 0; i < rawConfigured.size(); i++) {
            expandConfiguredLine(
                    tenantId,
                    rawConfigured.get(i),
                    "/configuredLines/" + i,
                    defaultLocationId,
                    expandedRequests,
                    variantIdsToVerify);
        }

        verifyVariantsEligible(tenantId, variantIdsToVerify);
        return expandedRequests;
    }

    private DirectDemandResolution resolveInventoryOrUnavailable(
            UUID tenantId, String commandHash, List<VariantLocationRequest> requests) {
        Map<UUID, Set<UUID>> variantsByLocation = new LinkedHashMap<>();
        for (VariantLocationRequest req : requests) {
            variantsByLocation
                    .computeIfAbsent(req.locationId(), ignored -> new LinkedHashSet<>())
                    .add(req.variantId());
        }

        Map<String, InventoryItem> itemByVariantLocation = new LinkedHashMap<>();
        Map<UUID, InventoryItem> itemById = new LinkedHashMap<>();
        for (Map.Entry<UUID, Set<UUID>> entry : variantsByLocation.entrySet()) {
            UUID locId = entry.getKey();
            StockLocation location = locationRepository
                    .findById(tenantId, locId)
                    .orElseThrow(() -> CommerceOsException.notFound("Stock location " + locId + " was not found."));
            if (!location.active()) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Stock location " + locId + " is inactive.");
            }
            List<InventoryItem> items =
                    itemRepository.findByVariantIdsAndLocation(tenantId, List.copyOf(entry.getValue()), locId);
            for (InventoryItem item : items) {
                itemByVariantLocation.put(item.variantId() + "|" + item.locationId(), item);
                itemById.put(item.id(), item);
            }
        }

        List<RawInventoryDemand> rawDemands = new ArrayList<>(requests.size());
        for (VariantLocationRequest req : requests) {
            InventoryItem inv = itemByVariantLocation.get(req.variantId() + "|" + req.locationId());
            if (inv == null) {
                return new DirectDemandResolution(
                        null,
                        new ReserveAndAllocateOutcome.InsufficientStock(
                                null,
                                req.variantId(),
                                "Insufficient available inventory for variant " + req.variantId() + "."));
            }
            rawDemands.add(new RawInventoryDemand(
                    inv.id(), req.variantId(), req.quantity(), req.orderItemId(), req.orderItemAddonId()));
        }

        return new DirectDemandResolution(
                new PreparedReservationDemand(ReservationDemand.aggregate(rawDemands), itemById, commandHash), null);
    }

    private void expandConfiguredLine(
            UUID tenantId,
            ReservationConfiguredLineInput cfgLine,
            String ptr,
            UUID defaultLocationId,
            List<VariantLocationRequest> expandedRequests,
            Set<UUID> variantIdsToVerify) {
        if (cfgLine == null || cfgLine.productId() == null || cfgLine.variantId() == null) {
            throw CommerceOsException.validationFailed(
                    "Invalid configured reservation line.",
                    List.of(new FieldViolation(ptr, "productId and variantId are required.", "REQUIRED")));
        }
        if (cfgLine.quantity() <= 0 || cfgLine.quantity() > ReservationDemand.MAX_LINE_QUANTITY) {
            throw CommerceOsException.validationFailed(
                    "Invalid configured reservation quantity.",
                    List.of(new FieldViolation(
                            ptr + "/quantity", "Quantity must be between 1 and 1000000.", "OUT_OF_RANGE")));
        }

        ValidatedProductConfiguration validated =
                catalogReadFacade.validateProductConfiguration(new ValidateProductConfigurationCommand(
                        tenantId,
                        cfgLine.productId(),
                        cfgLine.variantId(),
                        cfgLine.addonSelections(),
                        cfgLine.requirePublishedProduct()));
        UUID locId = cfgLine.locationId() != null ? cfgLine.locationId() : defaultLocationId;

        variantIdsToVerify.add(validated.variantId());
        expandedRequests.add(new VariantLocationRequest(
                validated.variantId(), locId, cfgLine.quantity(), cfgLine.orderItemId(), null, ptr));

        for (ComponentRequirement req : validated.componentRequirements()) {
            int scaledQty = ReservationDemand.multiplyQuantitySafely(
                    cfgLine.quantity(), req.quantity(), ptr + "/componentRequirements");
            variantIdsToVerify.add(req.componentVariantId());
            expandedRequests.add(new VariantLocationRequest(
                    req.componentVariantId(), locId, scaledQty, cfgLine.orderItemId(), null, ptr));
        }
    }

    private UUID resolveDefaultLocationIfNeeded(
            UUID tenantId,
            UUID commandLocationId,
            List<ReservationLineInput> lines,
            List<ReservationConfiguredLineInput> configuredLines) {
        boolean anyMissingLineLocation = lines.stream().anyMatch(l -> l != null && l.locationId() == null)
                || configuredLines.stream().anyMatch(l -> l != null && l.locationId() == null);
        if (!anyMissingLineLocation && commandLocationId == null) {
            return null;
        }
        if (commandLocationId != null) {
            StockLocation loc = locationRepository
                    .findById(tenantId, commandLocationId)
                    .orElseThrow(() -> CommerceOsException.notFound("Stock location was not found."));
            if (!loc.active()) {
                throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Requested stock location is inactive.");
            }
            return loc.id();
        }
        return locationRepository
                .findActive(tenantId)
                .map(StockLocation::id)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Tenant has no active stock location."));
    }

    private void verifyVariantsEligible(UUID tenantId, Set<UUID> variantIds) {
        Map<UUID, VariantSummary> summaries =
                catalogReadFacade.findVariantSummariesByIds(tenantId, List.copyOf(variantIds));
        List<FieldViolation> violations = new ArrayList<>();
        for (UUID variantId : variantIds) {
            VariantSummary summary = summaries.get(variantId);
            if (summary == null) {
                violations.add(new FieldViolation(
                        "/lines", "Variant " + variantId + " does not exist for this tenant.", "VARIANT_NOT_FOUND"));
                continue;
            }
            if (!summary.variantActive()) {
                violations.add(new FieldViolation(
                        "/lines", "Variant " + variantId + " is inactive and cannot be reserved.", "VARIANT_INACTIVE"));
            }
            if (summary.productStatus() == ProductStatus.ARCHIVED) {
                violations.add(new FieldViolation(
                        "/lines",
                        "Product for variant " + variantId + " is ARCHIVED and cannot be reserved.",
                        "PRODUCT_ARCHIVED"));
            }
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Variant is not eligible for stock reservation.", violations);
        }
    }

    private PreparedReservationDemand resolveInventoryAndHash(
            UUID tenantId, String commandHash, List<VariantLocationRequest> requests) {
        Map<UUID, Set<UUID>> variantsByLocation = new LinkedHashMap<>();
        for (VariantLocationRequest req : requests) {
            variantsByLocation
                    .computeIfAbsent(req.locationId(), ignored -> new LinkedHashSet<>())
                    .add(req.variantId());
        }

        Map<UUID, StockLocation> locationById = new LinkedHashMap<>();
        Map<String, InventoryItem> itemByVariantLocation = new LinkedHashMap<>();
        Map<UUID, InventoryItem> itemById = new LinkedHashMap<>();
        for (Map.Entry<UUID, Set<UUID>> entry : variantsByLocation.entrySet()) {
            UUID locId = entry.getKey();
            StockLocation location = locationRepository
                    .findById(tenantId, locId)
                    .orElseThrow(() -> CommerceOsException.notFound("Stock location " + locId + " was not found."));
            if (!location.active()) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Stock location " + locId + " is inactive.");
            }
            locationById.put(locId, location);
            List<InventoryItem> items =
                    itemRepository.findByVariantIdsAndLocation(tenantId, List.copyOf(entry.getValue()), locId);
            for (InventoryItem item : items) {
                itemByVariantLocation.put(item.variantId() + "|" + item.locationId(), item);
                itemById.put(item.id(), item);
            }
        }

        List<RawInventoryDemand> rawDemands = new ArrayList<>(requests.size());
        for (VariantLocationRequest req : requests) {
            InventoryItem inv = itemByVariantLocation.get(req.variantId() + "|" + req.locationId());
            if (inv == null) {
                throw CommerceOsException.notFound("Inventory item was not found for variant "
                        + req.variantId()
                        + " at location "
                        + locationById.get(req.locationId()).code()
                        + ".");
            }
            rawDemands.add(new RawInventoryDemand(
                    inv.id(), req.variantId(), req.quantity(), req.orderItemId(), req.orderItemAddonId()));
        }

        List<AggregatedDemandItem> aggregated = ReservationDemand.aggregate(rawDemands);
        return new PreparedReservationDemand(aggregated, itemById, commandHash);
    }

    private int resolveEffectiveTtlMinutes(UUID tenantId, Integer ttlMinutesOverride) {
        if (ttlMinutesOverride != null) {
            return ReservationTtlPolicy.validateTtlMinutes(ttlMinutesOverride, "/ttlMinutesOverride");
        }
        int configured = tenantDirectory.findReservationTtlMinutes(tenantId);
        return ReservationTtlPolicy.validateTtlMinutes(configured, "/reservationTtlMinutes");
    }

    private StockReservationGroup lockGroupByTarget(UUID tenantId, TargetSpec target) {
        Optional<StockReservationGroup> locked = target.reservationId() != null
                ? reservationRepository.lockGroupById(tenantId, target.reservationId())
                : reservationRepository.lockGroupByOperationKey(tenantId, target.operationKey());
        return locked.orElseThrow(() -> CommerceOsException.notFound("Stock reservation was not found."));
    }

    private ReservationResult buildResult(StockReservationGroup group, boolean idempotentReplay) {
        List<ReservationLineView> views =
                reservationRepository.findLineViewsByReservationId(group.tenantId(), group.id());
        List<ReservationLineResult> lines = new ArrayList<>(views.size());
        for (ReservationLineView view : views) {
            StockReservation line = view.reservation();
            lines.add(new ReservationLineResult(
                    line.id(),
                    line.inventoryId(),
                    view.variantId(),
                    view.locationId(),
                    line.quantity(),
                    line.status(),
                    line.expiresAt(),
                    line.orderItemId(),
                    line.orderItemAddonId()));
        }
        return new ReservationResult(
                group.id(),
                group.tenantId(),
                group.operationKey(),
                group.orderId(),
                group.status(),
                group.expiresAt(),
                group.resolvedAt(),
                idempotentReplay,
                List.copyOf(lines));
    }

    private record TargetSpec(UUID reservationId, String operationKey) {}

    private static TargetSpec validateTarget(UUID reservationId, String operationKey) {
        if (reservationId != null) {
            return new TargetSpec(reservationId, null);
        }
        List<FieldViolation> violations = new ArrayList<>();
        String cleanOpKey = normalizeRequiredScalar(
                operationKey, "/operationKey", "Operation key", InventoryInputPolicy.MAX_OPERATION_KEY, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Either reservationId or operationKey is required.", violations);
        }
        return new TargetSpec(null, cleanOpKey);
    }

    private static String validateActorId(String rawActorId) {
        List<FieldViolation> violations = new ArrayList<>();
        String candidate = rawActorId == null || rawActorId.isBlank() ? "system:inventory" : rawActorId;
        String normalized = normalizeRequiredScalar(
                candidate, "/actorId", "Actor ID", InventoryInputPolicy.MAX_ACTOR_ID, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid actor metadata.", violations);
        }
        return normalized;
    }

    private static String validateOptionalReason(String rawReason) {
        List<FieldViolation> violations = new ArrayList<>();
        String normalized =
                normalizeOptionalScalar(rawReason, "/reason", "Reason", InventoryInputPolicy.MAX_REASON, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid reservation reason.", violations);
        }
        return normalized;
    }

    private static String normalizeRequiredScalar(
            String raw, String pointer, String label, int maxLength, List<FieldViolation> violations) {
        return InventoryInputPolicy.normalizeScalar(raw, pointer, label, maxLength, true, violations);
    }

    private static String normalizeOptionalScalar(
            String raw, String pointer, String label, int maxLength, List<FieldViolation> violations) {
        return InventoryInputPolicy.normalizeScalar(raw, pointer, label, maxLength, false, violations);
    }

    private void recordOutcomeCounter(String operation, String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.inventory.reservation.operations", "operation", operation, "outcome", outcome)
                    .increment();
        }
    }
}
