package com.commerceos.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.inventory.domain.InventoryBalance;
import com.commerceos.inventory.domain.InventoryInputPolicy;
import com.commerceos.inventory.domain.StockMovementDelta;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Pure domain unit tests for inventory balance invariants, all 13 ledger movement transition rules,
 * checked integer math, and India stock-location/input validation policies.
 */
class InventoryDomainUnitTests {

    @Test
    void availableExcludesReservedAllocatedAndQuarantine() {
        InventoryBalance balance = new InventoryBalance(25, 6, 4, 8, 5);
        assertThat(balance.available()).isEqualTo(15);
        assertThat(balance.quarantine()).isEqualTo(8);
    }

    @Test
    void negativeBucketsRejectedAndOverCommitmentReturnsStockUnavailable() {
        assertThatThrownBy(() -> new InventoryBalance(-1, 0, 0, 0, 0))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        assertThatThrownBy(() -> new InventoryBalance(5, 4, 2, 0, 0))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.STOCK_UNAVAILABLE);

        InventoryBalance exactCommitment = new InventoryBalance(5, 3, 2, 0, 0);
        assertThat(exactCommitment.available()).isZero();
    }

    @Test
    void applyDeltaGuardsAgainstIntegerOverflowAndNegativeResult() {
        InventoryBalance nearMax = new InventoryBalance(Integer.MAX_VALUE, 0, 0, 0, 0);
        assertThatThrownBy(() -> nearMax.applyDelta(new StockMovementDelta(1, 0, 0, 0)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> {
                    CommerceOsException coe = (CommerceOsException) ex;
                    assertThat(coe.errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED);
                    assertThat(coe.violations().getFirst().code()).isEqualTo("STOCK_OVERFLOW");
                });

        InventoryBalance low = new InventoryBalance(3, 1, 0, 0, 0);
        assertThat(low.applyDelta(new StockMovementDelta(-1, 0, 0, 0)).available())
                .isEqualTo(1);
        assertThatThrownBy(() -> low.applyDelta(new StockMovementDelta(-3, 0, 0, 0)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.STOCK_UNAVAILABLE);
        assertThatThrownBy(() -> low.applyDelta(new StockMovementDelta(-4, 0, 0, 0)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex)
                                .violations()
                                .getFirst()
                                .code())
                        .isEqualTo("NEGATIVE_STOCK"));
    }

    static Stream<Arguments> validMovementDeltas() {
        return Stream.of(
                Arguments.of(StockMovementType.INITIALIZE, new StockMovementDelta(0, 0, 0, 0)),
                Arguments.of(StockMovementType.INITIALIZE, new StockMovementDelta(12, 0, 0, 2)),
                Arguments.of(StockMovementType.RESTOCK, new StockMovementDelta(10, 0, 0, 0)),
                Arguments.of(StockMovementType.COUNT_CORRECTION, new StockMovementDelta(-3, 0, 0, 0)),
                Arguments.of(StockMovementType.COUNT_CORRECTION, new StockMovementDelta(4, 0, 0, 0)),
                Arguments.of(StockMovementType.DAMAGE_WRITE_OFF, new StockMovementDelta(-2, 0, 0, -1)),
                Arguments.of(StockMovementType.QUARANTINE_MOVE, new StockMovementDelta(-2, 0, 0, 2)),
                Arguments.of(StockMovementType.QUARANTINE_MOVE, new StockMovementDelta(1, 0, 0, -1)),
                Arguments.of(StockMovementType.RESERVE, new StockMovementDelta(0, 2, 0, 0)),
                Arguments.of(StockMovementType.RESERVE_RELEASE, new StockMovementDelta(0, -2, 0, 0)),
                Arguments.of(StockMovementType.RESERVE_EXPIRE, new StockMovementDelta(0, -1, 0, 0)),
                Arguments.of(StockMovementType.ALLOCATE, new StockMovementDelta(0, -2, 2, 0)),
                Arguments.of(StockMovementType.ALLOCATE_RELEASE, new StockMovementDelta(0, 0, -2, 0)),
                Arguments.of(StockMovementType.DISPATCH, new StockMovementDelta(-2, 0, -2, 0)),
                Arguments.of(StockMovementType.RETURN_RESTOCK, new StockMovementDelta(1, 0, 0, 0)),
                Arguments.of(StockMovementType.RETURN_QUARANTINE, new StockMovementDelta(0, 0, 0, 1)));
    }

    @ParameterizedTest(name = "Valid delta {1} accepted for {0}")
    @MethodSource("validMovementDeltas")
    void validDeltasAcceptedForMovementType(StockMovementType type, StockMovementDelta delta) {
        delta.validateForType(type);
    }

    static Stream<Arguments> invalidMovementDeltas() {
        return Stream.of(
                Arguments.of(StockMovementType.RESTOCK, StockMovementDelta.zero()),
                Arguments.of(StockMovementType.RESTOCK, new StockMovementDelta(-1, 0, 0, 0)),
                Arguments.of(StockMovementType.INITIALIZE, new StockMovementDelta(0, 1, 0, 0)),
                Arguments.of(StockMovementType.DAMAGE_WRITE_OFF, new StockMovementDelta(1, 0, 0, 0)),
                Arguments.of(StockMovementType.QUARANTINE_MOVE, new StockMovementDelta(-2, 0, 0, 1)),
                Arguments.of(StockMovementType.RESERVE, new StockMovementDelta(-1, 1, 0, 0)),
                Arguments.of(StockMovementType.RESERVE_RELEASE, new StockMovementDelta(0, 1, 0, 0)),
                Arguments.of(StockMovementType.RESERVE_EXPIRE, new StockMovementDelta(-1, -1, 0, 0)),
                Arguments.of(StockMovementType.ALLOCATE, new StockMovementDelta(0, -2, 1, 0)),
                Arguments.of(StockMovementType.ALLOCATE_RELEASE, new StockMovementDelta(0, 1, -1, 0)),
                Arguments.of(StockMovementType.DISPATCH, new StockMovementDelta(-2, 0, -1, 0)),
                Arguments.of(StockMovementType.RETURN_RESTOCK, new StockMovementDelta(1, 0, 0, 1)),
                Arguments.of(StockMovementType.RETURN_QUARANTINE, new StockMovementDelta(1, 0, 0, 0)));
    }

    @ParameterizedTest(name = "Invalid delta {1} rejected for {0}")
    @MethodSource("invalidMovementDeltas")
    void invalidDeltasRejectedForMovementType(StockMovementType type, StockMovementDelta delta) {
        assertThatThrownBy(() -> delta.validateForType(type))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
    }

    @Test
    void indiaLocationCodesPinsStatesAndControlCharsValidated() {
        List<FieldViolation> violations = new ArrayList<>();
        assertThat(InventoryInputPolicy.normalizeLocationCode("BLR-MAIN_01", "/code", violations))
                .isEqualTo("blr-main_01");
        assertThat(InventoryInputPolicy.normalizeStateCode("ka", "/stateCode", violations))
                .isEqualTo("KA");
        assertThat(InventoryInputPolicy.normalizeStateCode("29", "/stateCode", violations))
                .isEqualTo("29");
        assertThat(InventoryInputPolicy.normalizePostalCode("560001", "/postalCode", violations))
                .isEqualTo("560001");
        assertThat(InventoryInputPolicy.normalizeCountryCode(" ", "/countryCode", violations))
                .isEqualTo("IN");
        assertThat(violations).isEmpty();

        List<FieldViolation> invalid = new ArrayList<>();
        InventoryInputPolicy.normalizeLocationCode("a", "/code", invalid);
        InventoryInputPolicy.normalizeStateCode("XX", "/stateCode", invalid);
        InventoryInputPolicy.normalizePostalCode("056001", "/postalCode", invalid);
        InventoryInputPolicy.normalizeCountryCode("US", "/countryCode", invalid);
        InventoryInputPolicy.normalizeScalar("Valid\u202EBidi", "/name", "Location name", 120, true, invalid);
        InventoryInputPolicy.normalizeScalar("Zero\u200BWidth", "/reason", "Reason", 300, true, invalid);
        InventoryInputPolicy.normalizeScalar("Ctrl\u0007Char", "/reason2", "Reason", 300, true, invalid);

        assertThat(invalid)
                .extracting(FieldViolation::pointer)
                .contains("/code", "/stateCode", "/postalCode", "/countryCode", "/name", "/reason", "/reason2");
    }
}
