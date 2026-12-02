package com.commerceos.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.inventory.domain.InventoryBalance;
import com.commerceos.inventory.domain.ReservationDemand;
import com.commerceos.inventory.domain.ReservationDemand.AggregatedDemandItem;
import com.commerceos.inventory.domain.ReservationDemand.CanonicalAddonSelection;
import com.commerceos.inventory.domain.ReservationDemand.CanonicalConfiguredLine;
import com.commerceos.inventory.domain.ReservationDemand.CanonicalDirectLine;
import com.commerceos.inventory.domain.ReservationDemand.RawInventoryDemand;
import com.commerceos.inventory.domain.ReservationReconciliationReport;
import com.commerceos.inventory.domain.ReservationReconciliationReport.ItemReservationReconciliation;
import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.inventory.domain.ReservationTtlPolicy;
import com.commerceos.inventory.domain.StockMovementDelta;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.inventory.domain.StockReservation;
import com.commerceos.inventory.domain.StockReservationGroup;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure domain unit suite verifying Phase 4B reservation math, overflow guards, demand deduplication,
 * canonical idempotency request hashing, TTL bounds, state invariants, and movement deltas.
 */
class ReservationDomainUnitTests {

    @Test
    void ttlPolicyEnforcesDefaultAndBounds() {
        assertThat(ReservationTtlPolicy.DEFAULT_TTL_MINUTES).isEqualTo(15);
        assertThat(ReservationTtlPolicy.resolveTtlMinutes(null)).isEqualTo(15);
        assertThat(ReservationTtlPolicy.resolveTtlMinutes(5)).isEqualTo(5);
        assertThat(ReservationTtlPolicy.resolveTtlMinutes(30)).isEqualTo(30);

        assertThatThrownBy(() -> ReservationTtlPolicy.resolveTtlMinutes(4))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> ReservationTtlPolicy.resolveTtlMinutes(31))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
    }

    @Test
    void checkedMultiplicationAndAggregationGuardOverflowAndBounds() {
        assertThat(ReservationDemand.multiplyQuantitySafely(4, 3, "/line/0")).isEqualTo(12);

        assertThatThrownBy(() -> ReservationDemand.multiplyQuantitySafely(0, 2, "/line/0"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        assertThatThrownBy(() -> ReservationDemand.multiplyQuantitySafely(Integer.MAX_VALUE, 2, "/line/0"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        UUID invId = UUID.randomUUID();
        assertThatThrownBy(() -> ReservationDemand.aggregate(List.of(
                        new RawInventoryDemand(invId, UUID.randomUUID(), 600_000, null, null),
                        new RawInventoryDemand(invId, UUID.randomUUID(), 500_000, null, null))))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        assertThatThrownBy(() -> ReservationDemand.aggregate(
                        List.of(new RawInventoryDemand(invId, UUID.randomUUID(), 1, null, UUID.randomUUID()))))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
    }

    @Test
    void aggregationMergesSharedComponentAndBasePlusComponentAndProducesOrderIndependentHash() {
        UUID invA = UUID.fromString("ffffffff-0000-0000-0000-000000000002");
        UUID invB = UUID.fromString("11111111-0000-0000-0000-000000000001");
        UUID varA = UUID.randomUUID();
        UUID varB = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID item1 = UUID.randomUUID();
        UUID item2 = UUID.randomUUID();

        List<AggregatedDemandItem> firstOrder = ReservationDemand.aggregate(List.of(
                new RawInventoryDemand(invA, varA, 2, item1, null),
                new RawInventoryDemand(invB, varB, 2, item1, null),
                new RawInventoryDemand(invA, varA, 1, item2, null),
                new RawInventoryDemand(invB, varB, 3, item2, null)));

        List<AggregatedDemandItem> reversedOrder = ReservationDemand.aggregate(List.of(
                new RawInventoryDemand(invB, varB, 3, item2, null),
                new RawInventoryDemand(invA, varA, 1, item2, null),
                new RawInventoryDemand(invB, varB, 2, item1, null),
                new RawInventoryDemand(invA, varA, 2, item1, null)));

        assertThat(firstOrder).hasSize(2);
        assertThat(firstOrder.getFirst().inventoryId()).isEqualTo(invB);
        assertThat(firstOrder.getFirst().totalQuantity()).isEqualTo(5);
        assertThat(firstOrder.get(1).inventoryId()).isEqualTo(invA);
        assertThat(firstOrder.get(1).totalQuantity()).isEqualTo(3);

        String hash1 = ReservationDemand.computeCanonicalRequestHash(orderId, firstOrder);
        String hash2 = ReservationDemand.computeCanonicalRequestHash(orderId, reversedOrder);
        assertThat(hash1).hasSize(64).matches("^[0-9a-f]{64}$").isEqualTo(hash2);

        List<AggregatedDemandItem> changedQty = ReservationDemand.aggregate(List.of(
                new RawInventoryDemand(invA, varA, 3, item1, null),
                new RawInventoryDemand(invB, varB, 6, item2, null)));
        assertThat(ReservationDemand.computeCanonicalRequestHash(orderId, changedQty))
                .isNotEqualTo(hash1);
        assertThat(ReservationDemand.computeCanonicalRequestHash(UUID.randomUUID(), firstOrder))
                .isNotEqualTo(hash1);
    }

    @Test
    void movementDeltasPreserveReservationAccountingInvariantsAndReconciliationDetectsMismatch() {
        InventoryBalance start = new InventoryBalance(10, 0, 0, 0, 2);
        StockMovementDelta reserveDelta = new StockMovementDelta(0, 4, 0, 0);
        reserveDelta.validateForType(StockMovementType.RESERVE);
        InventoryBalance reserved = start.applyDelta(reserveDelta);
        assertThat(reserved.onHand()).isEqualTo(10);
        assertThat(reserved.reserved()).isEqualTo(4);
        assertThat(reserved.available()).isEqualTo(6);

        StockMovementDelta releaseDelta = new StockMovementDelta(0, -1, 0, 0);
        releaseDelta.validateForType(StockMovementType.RESERVE_RELEASE);
        InventoryBalance released = reserved.applyDelta(releaseDelta);
        assertThat(released.reserved()).isEqualTo(3);
        assertThat(released.available()).isEqualTo(7);

        StockMovementDelta expireDelta = new StockMovementDelta(0, -1, 0, 0);
        expireDelta.validateForType(StockMovementType.RESERVE_EXPIRE);
        InventoryBalance expired = released.applyDelta(expireDelta);
        assertThat(expired.reserved()).isEqualTo(2);
        assertThat(expired.available()).isEqualTo(8);

        StockMovementDelta allocateDelta = new StockMovementDelta(0, -2, 2, 0);
        allocateDelta.validateForType(StockMovementType.ALLOCATE);
        InventoryBalance allocated = expired.applyDelta(allocateDelta);
        assertThat(allocated.reserved()).isZero();
        assertThat(allocated.allocated()).isEqualTo(2);
        assertThat(allocated.available()).isEqualTo(8);

        UUID resId = UUID.randomUUID();
        UUID invId = UUID.randomUUID();
        assertThat(ReservationDemand.deriveLineOperationKey(resId, invId)).isEqualTo(resId + ":" + invId);
        assertThat(ReservationDemand.deriveMovementOperationKey(resId, invId, "allocate"))
                .isEqualTo("resv:" + resId + ":" + invId + ":allocate");

        Instant created = Instant.parse("2026-12-01T10:00:00Z");
        StockReservationGroup group = new StockReservationGroup(
                resId,
                UUID.randomUUID(),
                "chk-op-1",
                "a".repeat(64),
                null,
                ReservationStatus.ACTIVE,
                created.plusSeconds(900),
                null,
                created,
                created);
        assertThat(group.status()).isEqualTo(ReservationStatus.ACTIVE);

        StockReservation line = new StockReservation(
                UUID.randomUUID(),
                group.tenantId(),
                resId,
                null,
                null,
                null,
                invId,
                2,
                ReservationStatus.ACTIVE,
                group.expiresAt(),
                resId + ":" + invId,
                created,
                created);
        assertThat(line.quantity()).isEqualTo(2);

        ReservationReconciliationReport mismatched = new ReservationReconciliationReport(
                group.tenantId(),
                created,
                1,
                0,
                1,
                0,
                1,
                List.of(new ItemReservationReconciliation(invId, UUID.randomUUID(), UUID.randomUUID(), 2, 0, true)));
        assertThat(mismatched.balanced()).isFalse();
    }

    @Test
    void canonicalCommandHashIsStableAcrossReorderingAndSensitiveToPayloadMutation() {
        UUID orderId = UUID.randomUUID();
        UUID loc1 = UUID.randomUUID();
        UUID prod1 = UUID.randomUUID();
        UUID var1 = UUID.randomUUID();
        UUID var2 = UUID.randomUUID();
        UUID addon1 = UUID.randomUUID();
        UUID addon2 = UUID.randomUUID();

        String h1 = ReservationDemand.computeCanonicalCommandHash(
                orderId,
                List.of(new CanonicalDirectLine(var2, loc1, 1, null, null)),
                List.of(new CanonicalConfiguredLine(
                        prod1,
                        var1,
                        loc1,
                        2,
                        false,
                        null,
                        List.of(
                                new CanonicalAddonSelection(addon1, "MESSI"),
                                new CanonicalAddonSelection(addon2, "10")))));

        String h2 = ReservationDemand.computeCanonicalCommandHash(
                orderId,
                List.of(new CanonicalDirectLine(var2, loc1, 1, null, null)),
                List.of(new CanonicalConfiguredLine(
                        prod1,
                        var1,
                        loc1,
                        2,
                        false,
                        null,
                        List.of(
                                new CanonicalAddonSelection(addon2, " 10 "),
                                new CanonicalAddonSelection(addon1, "MESSI")))));
        assertThat(h1).hasSize(64).matches("^[0-9a-f]{64}$").isEqualTo(h2);

        String alteredQty = ReservationDemand.computeCanonicalCommandHash(
                orderId,
                List.of(new CanonicalDirectLine(var2, loc1, 2, null, null)),
                List.of(new CanonicalConfiguredLine(
                        prod1,
                        var1,
                        loc1,
                        2,
                        false,
                        null,
                        List.of(
                                new CanonicalAddonSelection(addon1, "MESSI"),
                                new CanonicalAddonSelection(addon2, "10")))));
        assertThat(alteredQty).isNotEqualTo(h1);
    }
}
