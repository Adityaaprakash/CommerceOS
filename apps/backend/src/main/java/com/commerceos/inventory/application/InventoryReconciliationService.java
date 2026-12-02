package com.commerceos.inventory.application;

import com.commerceos.inventory.domain.InventoryReconciliationReport;
import com.commerceos.inventory.domain.InventoryReconciliationReport.ItemReconciliation;
import com.commerceos.inventory.domain.ReservationReconciliationReport;
import com.commerceos.inventory.domain.ReservationReconciliationReport.ItemReservationReconciliation;
import com.commerceos.inventory.internal.persistence.StockMovementJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockMovementJdbcRepository.ReconciliationSnapshotRow;
import com.commerceos.inventory.internal.persistence.StockReservationJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockReservationJdbcRepository.ReservationReconciliationRow;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reconciles persisted {@code inventory_items} balances against the immutable
 * {@code stock_movements} ledger using a read-only {@code REPEATABLE_READ} PostgreSQL snapshot.
 * Never mutates balances or rewrites ledger entries.
 */
@Service
public class InventoryReconciliationService {

    private final StockMovementJdbcRepository movementRepository;
    private final StockReservationJdbcRepository reservationRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final Clock clock;
    private final TransactionTemplate snapshotTxTemplate;

    public InventoryReconciliationService(
            StockMovementJdbcRepository movementRepository,
            StockReservationJdbcRepository reservationRepository,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.movementRepository = Objects.requireNonNull(movementRepository, "movementRepository must not be null");
        this.reservationRepository =
                Objects.requireNonNull(reservationRepository, "reservationRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.snapshotTxTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
        this.snapshotTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.snapshotTxTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshotTxTemplate.setReadOnly(true);
    }

    public InventoryReconciliationReport reconcileTenant(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        TenantContextHolder.assertCompatibleWithActiveTransaction(tenantId);
        Instant now = clock.instant();

        List<ReconciliationSnapshotRow> rows = snapshotTxTemplate.execute(status -> {
            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            try (TenantContextHolder.Scope ignored = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
                return movementRepository.fetchReconciliationSnapshot(tenantId);
            }
        });

        List<ReconciliationSnapshotRow> safeRows = rows == null ? List.of() : rows;
        List<ItemReconciliation> mismatches = new ArrayList<>();
        int matched = 0;

        for (ReconciliationSnapshotRow row : safeRows) {
            boolean initMissing = !row.hasInitMovement() || row.movementCount() <= 0;
            boolean balanceDiffers = row.persistedOnHand() != row.ledgerOnHand()
                    || row.persistedReserved() != row.ledgerReserved()
                    || row.persistedAllocated() != row.ledgerAllocated()
                    || row.persistedQuarantine() != row.ledgerQuarantine();
            if (initMissing || balanceDiffers) {
                mismatches.add(new ItemReconciliation(
                        row.inventoryId(),
                        row.variantId(),
                        row.locationId(),
                        row.persistedOnHand(),
                        row.persistedReserved(),
                        row.persistedAllocated(),
                        row.persistedQuarantine(),
                        row.ledgerOnHand(),
                        row.ledgerReserved(),
                        row.ledgerAllocated(),
                        row.ledgerQuarantine(),
                        row.movementCount(),
                        initMissing));
            } else {
                matched++;
            }
        }
        return new InventoryReconciliationReport(
                tenantId, now, safeRows.size(), matched, mismatches.size(), mismatches);
    }

    public ReservationReconciliationReport reconcileTenantReservations(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        TenantContextHolder.assertCompatibleWithActiveTransaction(tenantId);
        Instant now = clock.instant();

        record SnapshotData(List<ReservationReconciliationRow> rows, int groupConsistencyErrors) {}
        SnapshotData data = snapshotTxTemplate.execute(status -> {
            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            try (TenantContextHolder.Scope ignored = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
                return new SnapshotData(
                        reservationRepository.fetchReservationReconciliationSnapshot(tenantId),
                        reservationRepository.countGroupConsistencyErrors(tenantId));
            }
        });

        List<ReservationReconciliationRow> safeRows = data == null || data.rows() == null ? List.of() : data.rows();
        int groupConsistencyErrors = data == null ? 0 : data.groupConsistencyErrors();
        List<ItemReservationReconciliation> mismatches = new ArrayList<>();
        int matched = 0;
        int reservedWithoutActiveHoldsCount = 0;

        for (ReservationReconciliationRow row : safeRows) {
            boolean matches = (long) row.persistedReserved() == row.activeReservedSum();
            if (matches) {
                matched++;
                continue;
            }
            boolean unbackedGap = row.persistedReserved() > 0 && row.activeReservedSum() == 0;
            if (unbackedGap) {
                reservedWithoutActiveHoldsCount++;
            }
            mismatches.add(new ItemReservationReconciliation(
                    row.inventoryId(),
                    row.variantId(),
                    row.locationId(),
                    row.persistedReserved(),
                    row.activeReservedSum(),
                    unbackedGap));
        }

        return new ReservationReconciliationReport(
                tenantId,
                now,
                safeRows.size(),
                matched,
                mismatches.size(),
                groupConsistencyErrors,
                reservedWithoutActiveHoldsCount,
                mismatches);
    }
}
