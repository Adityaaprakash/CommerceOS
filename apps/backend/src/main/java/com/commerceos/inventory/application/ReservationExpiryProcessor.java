package com.commerceos.inventory.application;

import com.commerceos.inventory.application.InventoryDtos.StockMutationEntry;
import com.commerceos.inventory.domain.ReservationDemand;
import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.inventory.domain.StockReservation;
import com.commerceos.inventory.domain.StockReservationGroup;
import com.commerceos.inventory.internal.persistence.StockReservationJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Worker-facing processor that discovers expired {@code ACTIVE} reservation groups per tenant and
 * expires each claimed group inside an independent {@code REQUIRES_NEW} PostgreSQL transaction
 * using {@code FOR UPDATE SKIP LOCKED} and deterministic ascending inventory locking.
 */
@Service
public class ReservationExpiryProcessor {

    private static final Logger log = LoggerFactory.getLogger(ReservationExpiryProcessor.class);
    private static final String REFERENCE_TYPE_GROUP = "STOCK_RESERVATION_GROUP";
    private static final String EXPIRY_ACTOR_ID = "worker:reservation-expiry";

    private final StockReservationJdbcRepository reservationRepository;
    private final InventoryMutationService mutationService;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MeterRegistry meterRegistry;

    public record TenantExpiryOutcome(int expiredCount, int failedCount, long oldestLagSeconds) {}

    public ReservationExpiryProcessor(
            StockReservationJdbcRepository reservationRepository,
            InventoryMutationService mutationService,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.reservationRepository =
                Objects.requireNonNull(reservationRepository, "reservationRepository must not be null");
        this.mutationService = Objects.requireNonNull(mutationService, "mutationService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public TenantExpiryOutcome expireTenantBatch(UUID tenantId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (batchSize < 1 || batchSize > 200) {
            throw new IllegalArgumentException("batchSize must be between 1 and 200");
        }

        List<UUID> candidateGroupIds = tenantTxExecutor.executeInNewTenantTransaction(
                tenantId, () -> reservationRepository.findDueExpiredGroupIds(tenantId, batchSize));

        int expiredCount = 0;
        int failedCount = 0;
        for (UUID groupId : candidateGroupIds) {
            long startNanos = System.nanoTime();
            try {
                boolean expired = Boolean.TRUE.equals(tenantTxExecutor.executeInNewTenantTransaction(
                        tenantId, () -> expireSingleClaimedGroup(tenantId, groupId)));
                if (expired) {
                    expiredCount++;
                    recordExpiryOutcome("expired", System.nanoTime() - startNanos);
                } else {
                    recordExpiryOutcome("skipped", System.nanoTime() - startNanos);
                }
            } catch (RuntimeException ex) {
                failedCount++;
                recordExpiryOutcome("failed", System.nanoTime() - startNanos);
                log.warn(
                        "Failed expiring stock reservation group {} for tenant {}: {}",
                        groupId,
                        tenantId,
                        ex.getMessage());
            }
        }

        long remainingLagSeconds = tenantTxExecutor.executeInNewTenantTransaction(
                tenantId, () -> reservationRepository.findOldestExpiredActiveLagSeconds(tenantId));
        return new TenantExpiryOutcome(expiredCount, failedCount, remainingLagSeconds);
    }

    private boolean expireSingleClaimedGroup(UUID tenantId, UUID groupId) {
        Optional<StockReservationGroup> claimed = reservationRepository.lockDueGroupCandidate(tenantId, groupId);
        if (claimed.isEmpty()) {
            return false;
        }
        StockReservationGroup group = claimed.get();
        List<StockReservation> lines = reservationRepository.lockLinesByReservationIdAscending(tenantId, group.id());
        if (lines.isEmpty()) {
            return false;
        }

        List<StockMutationEntry> entries = new ArrayList<>(lines.size());
        for (StockReservation line : lines) {
            entries.add(new StockMutationEntry(
                    line.inventoryId(),
                    StockMovementType.RESERVE_EXPIRE,
                    0,
                    -line.quantity(),
                    0,
                    0,
                    REFERENCE_TYPE_GROUP,
                    group.id(),
                    ReservationDemand.deriveMovementOperationKey(group.id(), line.inventoryId(), "expire"),
                    "Reservation hold expired past expires_at"));
        }

        mutationService.applyMutationsAtomically(tenantId, ActorType.SYSTEM, EXPIRY_ACTOR_ID, entries);
        Instant dbNow = reservationRepository.fetchDatabaseClockTimestamp();
        int updatedGroup = reservationRepository.updateGroupStatus(
                tenantId, group.id(), ReservationStatus.ACTIVE, ReservationStatus.EXPIRED, null, dbNow, dbNow);
        int updatedLines = reservationRepository.updateLinesStatusByReservationId(
                tenantId, group.id(), ReservationStatus.ACTIVE, ReservationStatus.EXPIRED, null, dbNow);
        return updatedGroup == 1 && updatedLines == lines.size();
    }

    private void recordExpiryOutcome(String outcome, long elapsedNanos) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.inventory.reservation.expiry.groups", "outcome", outcome)
                    .increment();
            meterRegistry
                    .timer("commerceos.inventory.reservation.expiry.duration", "outcome", outcome)
                    .record(elapsedNanos, TimeUnit.NANOSECONDS);
        }
    }
}
