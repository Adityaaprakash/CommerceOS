package com.commerceos.inventory.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Internal application port exported by {@code inventory} for atomic multi-item stock holds,
 * physical add-on component reservations, hold release, order allocation, and lookup.
 *
 * <p>No HTTP controllers are exposed directly in Phase 4B; checkout and order orchestration
 * call this port inside PostgreSQL tenant transactions.
 */
public interface InventoryReservationPort {

    ReservationResult reserve(ReserveStockCommand command);

    ReserveAndAllocateOutcome reserveAndAllocateDirectIfAvailable(ReserveStockCommand command);

    void attachOrderToAllocatedGroup(
            UUID tenantId, UUID reservationGroupId, UUID orderId, UUID orderItemId, Instant updatedAt);

    ReservationResult release(ReleaseReservationCommand command);

    ReservationResult allocate(AllocateReservationCommand command);

    LateCaptureAllocationOutcome recoverAndAllocateForLateCapture(LateCaptureAllocateCommand command);

    DispatchAllocatedResult dispatchAllocated(DispatchAllocatedCommand command);

    AllocatedCancellationReleaseResult releaseAllocatedForCancellation(AllocatedCancellationReleaseCommand command);

    Optional<ReservationResult> findById(UUID tenantId, UUID reservationId);

    Optional<ReservationResult> findByOperationKey(UUID tenantId, String operationKey);

    record ReserveStockCommand(
            UUID tenantId,
            String operationKey,
            UUID orderId,
            UUID locationId,
            Integer ttlMinutesOverride,
            ActorType actorType,
            String actorId,
            String reason,
            List<ReservationLineInput> lines,
            List<ReservationConfiguredLineInput> configuredLines) {}

    record ReservationLineInput(
            UUID variantId, UUID locationId, int quantity, UUID orderItemId, UUID orderItemAddonId) {}

    record ReservationConfiguredLineInput(
            UUID productId,
            UUID variantId,
            UUID locationId,
            int quantity,
            List<AddonSelectionInput> addonSelections,
            boolean requirePublishedProduct,
            UUID orderItemId) {}

    record ReleaseReservationCommand(
            UUID tenantId,
            UUID reservationId,
            String operationKey,
            ActorType actorType,
            String actorId,
            String reason) {}

    record AllocateReservationCommand(
            UUID tenantId,
            UUID reservationId,
            String operationKey,
            UUID orderId,
            ActorType actorType,
            String actorId,
            String reason) {}

    record LateCaptureAllocateCommand(
            UUID tenantId,
            UUID originalReservationId,
            UUID orderId,
            ActorType actorType,
            String actorId,
            String reason) {}

    sealed interface LateCaptureAllocationOutcome {
        record Allocated(UUID effectiveReservationGroupId, boolean recoveredAfterExpiry, boolean idempotentReplay)
                implements LateCaptureAllocationOutcome {}

        record InsufficientStock(UUID missingInventoryId, UUID missingVariantId, String safeReason)
                implements LateCaptureAllocationOutcome {}
    }

    sealed interface ReserveAndAllocateOutcome {
        record Allocated(ReservationResult reservation) implements ReserveAndAllocateOutcome {}

        record InsufficientStock(UUID missingInventoryId, UUID missingVariantId, String safeReason)
                implements ReserveAndAllocateOutcome {}
    }

    record ReservationResult(
            UUID reservationId,
            UUID tenantId,
            String operationKey,
            UUID orderId,
            ReservationStatus status,
            Instant expiresAt,
            Instant resolvedAt,
            boolean idempotentReplay,
            List<ReservationLineResult> lines) {

        public boolean isActive() {
            return status == ReservationStatus.ACTIVE;
        }
    }

    record DispatchLineDemand(UUID variantId, int quantity) {}

    record DispatchAllocatedCommand(
            UUID tenantId,
            UUID orderId,
            UUID shipmentId,
            UUID originLocationId,
            UUID stockReservationGroupId,
            ActorType actorType,
            String actorId,
            String reason,
            List<DispatchLineDemand> lines) {}

    record DispatchAllocatedLineResult(UUID inventoryId, UUID variantId, int quantityDeducted) {}

    record DispatchAllocatedResult(UUID shipmentId, List<DispatchAllocatedLineResult> lines) {}

    /** Releases only the unshipped allocated commitments attributable to the cancelled order lines. */
    record AllocatedCancellationReleaseCommand(
            UUID tenantId,
            UUID orderId,
            UUID stockReservationGroupId,
            UUID cancellationRequestId,
            ActorType actorType,
            String actorId,
            String reason,
            List<AllocatedCancellationLine> lines) {}

    record AllocatedCancellationLine(UUID orderItemId, int cancelledQuantity, int orderedQuantity) {}

    record AllocatedCancellationReleaseResult(
            UUID cancellationRequestId, boolean fullyReleased, List<DispatchAllocatedLineResult> lines) {}

    record ReservationLineResult(
            UUID id,
            UUID inventoryId,
            UUID variantId,
            UUID locationId,
            int quantity,
            ReservationStatus status,
            Instant expiresAt,
            UUID orderItemId,
            UUID orderItemAddonId) {}
}
