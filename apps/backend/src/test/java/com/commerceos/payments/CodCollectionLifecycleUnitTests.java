package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.CodCollectionSource;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CodCollectionLifecycleUnitTests {

    private static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-08T11:00:00Z");
    private static final Instant T2 = Instant.parse("2026-12-08T12:00:00Z");
    private static final Instant T3 = Instant.parse("2026-12-08T13:00:00Z");

    @Test
    void dueToCollectedToReconciledAdvancesVersionPreservesEvidenceAndSupportsIdempotentReplay() {
        CodCollection due =
                CodCollection.createDue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 115_00L, "INR", T0);
        assertThat(due.status()).isEqualTo(CodCollectionStatus.DUE);
        assertThat(due.version()).isEqualTo(1L);
        assertThat(due.collectedAmountPaise()).isNull();

        CodCollection collected =
                due.recordCollected(115_00L, CodCollectionSource.COURIER, "AWB-12345-CASH", "staff:mgr-1", T1, T1);
        assertThat(collected.status()).isEqualTo(CodCollectionStatus.COLLECTED);
        assertThat(collected.version()).isEqualTo(2L);
        assertThat(collected.collectedAmountPaise()).isEqualTo(115_00L);
        assertThat(collected.collectionSource()).isEqualTo(CodCollectionSource.COURIER);
        assertThat(collected.collectionEvidence()).isEqualTo("AWB-12345-CASH");
        assertThat(collected.collectedAt()).isEqualTo(T1);
        assertThat(collected.collectedBy()).isEqualTo("staff:mgr-1");

        // Idempotent replay with matching collection details returns identical instance without version bump.
        CodCollection collectReplay = collected.recordCollected(
                115_00L, CodCollectionSource.COURIER, "AWB-12345-CASH", "staff:mgr-2", T2, T2);
        assertThat(collectReplay).isSameAs(collected);

        // Conflicting evidence or source rejects with IDEMPOTENCY_CONFLICT.
        assertThatThrownBy(() -> collected.recordCollected(
                        115_00L, CodCollectionSource.MERCHANT, "AWB-12345-CASH", "staff:mgr-2", T2, T2))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.IDEMPOTENCY_CONFLICT));

        CodCollection reconciled = collected.recordReconciled("NEFT-2026-9988", "staff:fin-1", T2, T2);
        assertThat(reconciled.status()).isEqualTo(CodCollectionStatus.RECONCILED);
        assertThat(reconciled.version()).isEqualTo(3L);
        assertThat(reconciled.remittanceRef()).isEqualTo("NEFT-2026-9988");
        assertThat(reconciled.reconciledAt()).isEqualTo(T2);
        assertThat(reconciled.reconciledBy()).isEqualTo("staff:fin-1");
        assertThat(reconciled.collectionEvidence()).isEqualTo("AWB-12345-CASH");

        // Idempotent replay on RECONCILED returns same instance; mismatched remittance conflicts.
        assertThat(reconciled.recordReconciled("NEFT-2026-9988", "staff:fin-2", T3, T3))
                .isSameAs(reconciled);
        assertThatThrownBy(() -> reconciled.recordReconciled("NEFT-2026-DIFFERENT", "staff:fin-2", T3, T3))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.IDEMPOTENCY_CONFLICT));

        // RECONCILED is terminal.
        assertThat(reconciled.status().isTerminal()).isTrue();
        assertThatThrownBy(() -> reconciled.markFailed("Late dispute", T3))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));
        assertThatThrownBy(() -> reconciled.markReturned("Customer return after bank settlement", T3))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));
    }

    @Test
    void dueToFailedAndReturnedPreserveInvariantsAndEnforceTerminalGuards() {
        CodCollection due =
                CodCollection.createDue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 50_000L, "INR", T0);

        CodCollection failed = due.markFailed("Customer refused doorstep delivery after 3 attempts", T1);
        assertThat(failed.status()).isEqualTo(CodCollectionStatus.FAILED);
        assertThat(failed.failureReason()).isEqualTo("Customer refused doorstep delivery after 3 attempts");
        assertThat(failed.status().isTerminal()).isTrue();
        assertThat(failed.markFailed("Customer refused doorstep delivery after 3 attempts", T2))
                .isSameAs(failed);
        assertThatThrownBy(() -> failed.markFailed("Different reason", T2))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.IDEMPOTENCY_CONFLICT));
        assertThatThrownBy(() -> failed.recordCollected(50_000L, CodCollectionSource.MERCHANT, "CASH-1", "u1", T2, T2))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));

        CodCollection dueReturn = due.markReturned("Cancelled prior to dispatch", T1);
        assertThat(dueReturn.status()).isEqualTo(CodCollectionStatus.RETURNED);
        assertThat(dueReturn.collectedAmountPaise()).isNull();
        assertThat(dueReturn.returnReason()).isEqualTo("Cancelled prior to dispatch");
        assertThat(dueReturn.status().isTerminal()).isTrue();

        CodCollection collected =
                due.recordCollected(50_000L, CodCollectionSource.SHIPROCKET_WEBHOOK, "SR-COD-77", "webhook:sr", T1, T1);
        CodCollection collectedReturn = collected.markReturned("Customer RTO return after cash collection", T2);
        assertThat(collectedReturn.status()).isEqualTo(CodCollectionStatus.RETURNED);
        assertThat(collectedReturn.collectedAmountPaise()).isEqualTo(50_000L);
        assertThat(collectedReturn.collectionSource()).isEqualTo(CodCollectionSource.SHIPROCKET_WEBHOOK);
        assertThat(collectedReturn.collectionEvidence()).isEqualTo("SR-COD-77");
        assertThat(collectedReturn.collectedAt()).isEqualTo(T1);
        assertThat(collectedReturn.collectedBy()).isEqualTo("webhook:sr");
        assertThat(collectedReturn.remittanceRef()).isNull();
        assertThat(collectedReturn.reconciledAt()).isNull();
        assertThat(collectedReturn.returnReason()).isEqualTo("Customer RTO return after cash collection");
        assertThat(collectedReturn.markReturned("Customer RTO return after cash collection", T3))
                .isSameAs(collectedReturn);
    }

    @Test
    void guardsAmountMismatchTimestampOrderAndFieldBounds() {
        CodCollection due =
                CodCollection.createDue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 25_000L, "INR", T0);

        assertThatThrownBy(() -> due.recordCollected(24_900L, CodCollectionSource.MERCHANT, "EVID-1", "u1", T1, T1))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.CONFLICT));

        assertThatThrownBy(() -> due.recordCollected(25_000L, CodCollectionSource.MERCHANT, "  ", "u1", T1, T1))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED));

        assertThatThrownBy(
                        () -> due.recordCollected(25_000L, CodCollectionSource.MERCHANT, "x".repeat(256), "u1", T1, T1))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED));

        assertThatThrownBy(() -> due.recordReconciled("NEFT-1", "fin-1", T2, T2))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));

        CodCollection collected =
                due.recordCollected(25_000L, CodCollectionSource.MANUAL_DELIVERY, "POD-10", "driver-1", T2, T2);
        assertThatThrownBy(() -> collected.recordReconciled("NEFT-1", "fin-1", T1, T2))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.CONFLICT));
    }
}
