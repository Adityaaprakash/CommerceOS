package com.commerceos.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.inventory.domain.InventoryAdjustmentBucket;
import com.commerceos.inventory.domain.InventoryAdjustmentPolicy;
import com.commerceos.inventory.domain.InventoryAdjustmentPolicy.ValidatedAdjustment;
import com.commerceos.inventory.domain.InventoryAdjustmentReason;
import com.commerceos.inventory.domain.InventoryBalance;
import com.commerceos.inventory.domain.LowStockAlertPolicy;
import com.commerceos.inventory.domain.LowStockAlertPolicy.AlertTransition;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure domain unit tests for Phase 4C manual stock adjustment validation, canonical hashing,
 * integer overflow protection, and episode-based low-stock transition semantics.
 */
class InventoryAdjustmentAndAlertDomainUnitTests {

    private static final UUID INV_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");

    @Test
    void validatesReasonCodeBucketAndSignedQuantityRules() {
        ValidatedAdjustment restock = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID, InventoryAdjustmentReason.RESTOCK, 10, null, "Supplier carton", "op-1");
        assertThat(restock.delta().deltaOnHand()).isEqualTo(10);
        assertThat(restock.delta().deltaQuarantine()).isZero();

        ValidatedAdjustment countDown = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID,
                InventoryAdjustmentReason.COUNT_CORRECTION,
                -3,
                InventoryAdjustmentBucket.ON_HAND,
                "Cycle audit",
                "op-2");
        assertThat(countDown.delta().deltaOnHand()).isEqualTo(-3);

        ValidatedAdjustment quarantineWriteOff = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID,
                InventoryAdjustmentReason.DAMAGE_WRITE_OFF,
                -2,
                InventoryAdjustmentBucket.QUARANTINE,
                "Disposed stained return",
                "op-3");
        assertThat(quarantineWriteOff.delta().deltaOnHand()).isZero();
        assertThat(quarantineWriteOff.delta().deltaQuarantine()).isEqualTo(-2);

        ValidatedAdjustment toQuarantine = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID, InventoryAdjustmentReason.QUARANTINE_MOVE, -4, null, "Water damage", "op-4");
        assertThat(toQuarantine.delta().deltaOnHand()).isEqualTo(-4);
        assertThat(toQuarantine.delta().deltaQuarantine()).isEqualTo(4);

        ValidatedAdjustment releaseQuarantine = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID, InventoryAdjustmentReason.QUARANTINE_MOVE, 2, null, "Repacked good units", "op-5");
        assertThat(releaseQuarantine.delta().deltaOnHand()).isEqualTo(2);
        assertThat(releaseQuarantine.delta().deltaQuarantine()).isEqualTo(-2);
    }

    @Test
    void rejectsInvalidSignsBucketsZeroOverflowAndControlCharacters() {
        assertValidationError(
                () -> InventoryAdjustmentPolicy.validateAndBuild(
                        INV_ID, InventoryAdjustmentReason.RESTOCK, -1, null, "bad", "op"),
                "POSITIVE_REQUIRED");
        assertValidationError(
                () -> InventoryAdjustmentPolicy.validateAndBuild(
                        INV_ID,
                        InventoryAdjustmentReason.RESTOCK,
                        1,
                        InventoryAdjustmentBucket.QUARANTINE,
                        "bad",
                        "op"),
                "INVALID_BUCKET");
        assertValidationError(
                () -> InventoryAdjustmentPolicy.validateAndBuild(
                        INV_ID, InventoryAdjustmentReason.DAMAGE_WRITE_OFF, 2, null, "bad", "op"),
                "NEGATIVE_REQUIRED");
        assertValidationError(
                () -> InventoryAdjustmentPolicy.validateAndBuild(
                        INV_ID, InventoryAdjustmentReason.COUNT_CORRECTION, 0, null, "bad", "op"),
                "NON_ZERO_REQUIRED");
        assertValidationError(
                () -> InventoryAdjustmentPolicy.validateAndBuild(
                        INV_ID, InventoryAdjustmentReason.QUARANTINE_MOVE, Integer.MIN_VALUE, null, "bad", "op"),
                "STOCK_OVERFLOW");
        assertValidationError(
                () -> InventoryAdjustmentPolicy.validateAndBuild(
                        INV_ID, InventoryAdjustmentReason.RESTOCK, 1, null, "bad\u202Etxt", "op"),
                "INVALID_CHARACTERS");
    }

    @Test
    void canonicalHashFoldsNfcAndDetectsEveryPayloadDifference() {
        ValidatedAdjustment nfd = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID, InventoryAdjustmentReason.RESTOCK, 5, null, "  Cafe\u0301 restock  ", " op-nfc ");
        ValidatedAdjustment nfc = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID,
                InventoryAdjustmentReason.RESTOCK,
                5,
                InventoryAdjustmentBucket.ON_HAND,
                "Caf\u00e9 restock",
                "op-nfc");
        assertThat(nfd.canonicalRequestHash()).isEqualTo(nfc.canonicalRequestHash());
        assertThat(nfd.operationKey()).isEqualTo("op-nfc");

        ValidatedAdjustment differentQty = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID, InventoryAdjustmentReason.RESTOCK, 6, null, "Caf\u00e9 restock", "op-nfc");
        ValidatedAdjustment differentReason = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID, InventoryAdjustmentReason.RESTOCK, 5, null, "Other restock", "op-nfc");
        ValidatedAdjustment differentReasonCode = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID, InventoryAdjustmentReason.COUNT_CORRECTION, 5, null, "Caf\u00e9 restock", "op-nfc");
        ValidatedAdjustment differentBucket = InventoryAdjustmentPolicy.validateAndBuild(
                INV_ID,
                InventoryAdjustmentReason.DAMAGE_WRITE_OFF,
                -5,
                InventoryAdjustmentBucket.QUARANTINE,
                "Caf\u00e9 restock",
                "op-nfc");

        assertThat(differentQty.canonicalRequestHash()).isNotEqualTo(nfc.canonicalRequestHash());
        assertThat(differentReason.canonicalRequestHash()).isNotEqualTo(nfc.canonicalRequestHash());
        assertThat(differentReasonCode.canonicalRequestHash()).isNotEqualTo(nfc.canonicalRequestHash());
        assertThat(differentBucket.canonicalRequestHash()).isNotEqualTo(nfc.canonicalRequestHash());
    }

    @Test
    void lowStockEpisodeTriggersOnceAtThresholdAndRearmsStrictlyAboveThreshold() {
        InventoryBalance above = new InventoryBalance(10, 4, 0, 0, 5); // available = 6 > 5
        assertThat(LowStockAlertPolicy.isLowStock(above)).isFalse();
        AlertTransition stillHealthy = LowStockAlertPolicy.evaluateTransition(false, above);
        assertThat(stillHealthy).isEqualTo(new AlertTransition(false, false, false));

        InventoryBalance exactThreshold = new InventoryBalance(10, 5, 0, 0, 5); // available = 5 <= 5
        assertThat(LowStockAlertPolicy.isLowStock(exactThreshold)).isTrue();
        AlertTransition crossedDown = LowStockAlertPolicy.evaluateTransition(false, exactThreshold);
        assertThat(crossedDown).isEqualTo(new AlertTransition(true, true, false));

        InventoryBalance deeperLow = new InventoryBalance(10, 8, 0, 0, 5); // available = 2 <= 5
        AlertTransition alreadyActive = LowStockAlertPolicy.evaluateTransition(true, deeperLow);
        assertThat(alreadyActive).isEqualTo(new AlertTransition(true, false, false));

        InventoryBalance recovered = new InventoryBalance(14, 8, 0, 0, 5); // available = 6 > 5
        AlertTransition rearmed = LowStockAlertPolicy.evaluateTransition(true, recovered);
        assertThat(rearmed).isEqualTo(new AlertTransition(false, false, true));

        AlertTransition triggeredAgain = LowStockAlertPolicy.evaluateTransition(false, exactThreshold);
        assertThat(triggeredAgain).isEqualTo(new AlertTransition(true, true, false));
    }

    private static void assertValidationError(Runnable action, String expectedViolationCode) {
        assertThatThrownBy(action::run).isInstanceOf(CommerceOsException.class).satisfies(ex -> {
            CommerceOsException coe = (CommerceOsException) ex;
            assertThat(coe.errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED);
            assertThat(coe.violations()).anySatisfy(v -> assertThat(v.code()).isEqualTo(expectedViolationCode));
        });
    }
}
