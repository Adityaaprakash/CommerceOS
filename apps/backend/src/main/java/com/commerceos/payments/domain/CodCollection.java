package com.commerceos.payments.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable domain aggregate for a single tenant-scoped COD financial obligation ({@code
 * public.cod_collections}), strictly guarding monetary amounts, lifecycle state transitions,
 * collection evidence, and remittance reconciliation invariants.
 */
public record CodCollection(
        UUID id,
        UUID tenantId,
        UUID orderId,
        long expectedAmountPaise,
        Long collectedAmountPaise,
        String currency,
        CodCollectionStatus status,
        CodCollectionSource collectionSource,
        String collectionEvidence,
        Instant collectedAt,
        String collectedBy,
        String remittanceRef,
        Instant reconciledAt,
        String reconciledBy,
        String failureReason,
        String returnReason,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public static final long MAX_SAFE_PAISE = 9_007_199_254_740_991L;
    public static final int MAX_EVIDENCE_LENGTH = 255;
    public static final int MAX_REMITTANCE_LENGTH = 128;
    public static final int MAX_ACTOR_LENGTH = 128;
    public static final int MAX_REASON_LENGTH = 255;

    public CodCollection {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        validatePaise(expectedAmountPaise, "expectedAmountPaise");
        if (collectedAmountPaise != null) {
            validatePaise(collectedAmountPaise, "collectedAmountPaise");
        }
        if (!"INR".equals(currency)) {
            throw new IllegalArgumentException("currency must be INR");
        }
        Objects.requireNonNull(status, "status must not be null");
        if (version < 1L) {
            throw new IllegalArgumentException("version must be >= 1");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (updatedAt.isBefore(createdAt)) {
            throw new IllegalArgumentException("updatedAt cannot precede createdAt");
        }
        validateStateInvariants(
                expectedAmountPaise,
                collectedAmountPaise,
                status,
                collectionSource,
                collectionEvidence,
                collectedAt,
                collectedBy,
                remittanceRef,
                reconciledAt,
                reconciledBy,
                failureReason,
                returnReason);
    }

    public static CodCollection createDue(
            UUID id, UUID tenantId, UUID orderId, long expectedAmountPaise, String currency, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        return new CodCollection(
                id,
                tenantId,
                orderId,
                expectedAmountPaise,
                null,
                currency,
                CodCollectionStatus.DUE,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                1L,
                now,
                now);
    }

    public CodCollection recordCollected(
            long amountPaise,
            CodCollectionSource source,
            String evidence,
            String actorId,
            Instant collectedAtTs,
            Instant now) {
        Objects.requireNonNull(source, "source must not be null");
        Objects.requireNonNull(collectedAtTs, "collectedAt must not be null");
        Objects.requireNonNull(now, "now must not be null");
        String cleanEvidence = requireBoundedText(evidence, "collectionEvidence", MAX_EVIDENCE_LENGTH);
        String cleanActor = requireBoundedText(actorId, "collectedBy", MAX_ACTOR_LENGTH);

        if (amountPaise != expectedAmountPaise) {
            throw CommerceOsException.conflict("Collected COD amount (" + amountPaise
                    + ") must exactly match expected payable amount (" + expectedAmountPaise + ").");
        }

        if (status == CodCollectionStatus.COLLECTED) {
            if (collectedAmountPaise != null
                    && collectedAmountPaise == amountPaise
                    && collectionSource == source
                    && cleanEvidence.equals(collectionEvidence)) {
                return this;
            }
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT,
                    "COD collection has already been recorded with conflicting details.");
        }

        if (!status.canTransitionTo(CodCollectionStatus.COLLECTED)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Cannot record COD collection from status " + status.name() + ".");
        }

        Instant nextUpdated = now.isBefore(createdAt) ? createdAt : now;
        return new CodCollection(
                id,
                tenantId,
                orderId,
                expectedAmountPaise,
                amountPaise,
                currency,
                CodCollectionStatus.COLLECTED,
                source,
                cleanEvidence,
                collectedAtTs,
                cleanActor,
                null,
                null,
                null,
                null,
                null,
                version + 1L,
                createdAt,
                nextUpdated);
    }

    public CodCollection recordReconciled(
            String remittanceReference, String actorId, Instant reconciledAtTs, Instant now) {
        Objects.requireNonNull(reconciledAtTs, "reconciledAt must not be null");
        Objects.requireNonNull(now, "now must not be null");
        String cleanRemittance = requireBoundedText(remittanceReference, "remittanceRef", MAX_REMITTANCE_LENGTH);
        String cleanActor = requireBoundedText(actorId, "reconciledBy", MAX_ACTOR_LENGTH);

        if (status == CodCollectionStatus.RECONCILED) {
            if (cleanRemittance.equals(remittanceRef)) {
                return this;
            }
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT,
                    "COD collection has already been reconciled with a different remittance reference.");
        }

        if (!status.canTransitionTo(CodCollectionStatus.RECONCILED) || collectedAt == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Cannot reconcile COD collection from status " + status.name() + ".");
        }
        if (reconciledAtTs.isBefore(collectedAt)) {
            throw CommerceOsException.conflict("Reconciliation timestamp cannot precede cash collection timestamp.");
        }

        Instant nextUpdated = now.isBefore(createdAt) ? createdAt : now;
        return new CodCollection(
                id,
                tenantId,
                orderId,
                expectedAmountPaise,
                collectedAmountPaise,
                currency,
                CodCollectionStatus.RECONCILED,
                collectionSource,
                collectionEvidence,
                collectedAt,
                collectedBy,
                cleanRemittance,
                reconciledAtTs,
                cleanActor,
                null,
                null,
                version + 1L,
                createdAt,
                nextUpdated);
    }

    public CodCollection markFailed(String reason, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        String cleanReason = requireBoundedText(reason, "failureReason", MAX_REASON_LENGTH);

        if (status == CodCollectionStatus.FAILED) {
            if (cleanReason.equals(failureReason)) {
                return this;
            }
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT, "COD collection has already failed with a different reason.");
        }

        if (!status.canTransitionTo(CodCollectionStatus.FAILED)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Cannot mark COD collection FAILED from status " + status.name() + ".");
        }

        Instant nextUpdated = now.isBefore(createdAt) ? createdAt : now;
        return new CodCollection(
                id,
                tenantId,
                orderId,
                expectedAmountPaise,
                null,
                currency,
                CodCollectionStatus.FAILED,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                cleanReason,
                null,
                version + 1L,
                createdAt,
                nextUpdated);
    }

    public CodCollection markReturned(String reason, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        String cleanReason = requireBoundedText(reason, "returnReason", MAX_REASON_LENGTH);

        if (status == CodCollectionStatus.RETURNED) {
            if (cleanReason.equals(returnReason)) {
                return this;
            }
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT,
                    "COD collection is already marked RETURNED with a different reason.");
        }

        if (!status.canTransitionTo(CodCollectionStatus.RETURNED)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Cannot mark COD collection RETURNED from status " + status.name() + ".");
        }

        // Preserve any prior COLLECTED cash evidence for Phase 7C offline refund eligibility.
        Instant nextUpdated = now.isBefore(createdAt) ? createdAt : now;
        return new CodCollection(
                id,
                tenantId,
                orderId,
                expectedAmountPaise,
                collectedAmountPaise,
                currency,
                CodCollectionStatus.RETURNED,
                collectionSource,
                collectionEvidence,
                collectedAt,
                collectedBy,
                null,
                null,
                null,
                null,
                cleanReason,
                version + 1L,
                createdAt,
                nextUpdated);
    }

    private static void validatePaise(long amount, String field) {
        if (amount < 0L || amount > MAX_SAFE_PAISE) {
            throw new IllegalArgumentException(field + " out of safe INR paise bounds: " + amount);
        }
    }

    private static String requireBoundedText(String raw, String field, int maxLength) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.validationFailed(
                    field + " is required.",
                    java.util.List.of(new com.commerceos.shared.error.FieldViolation(
                            "/" + field, field + " must not be blank.", "REQUIRED")));
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw CommerceOsException.validationFailed(
                    field + " exceeds maximum length.",
                    java.util.List.of(new com.commerceos.shared.error.FieldViolation(
                            "/" + field, field + " must be <= " + maxLength + " characters.", "MAX_LENGTH")));
        }
        return trimmed;
    }

    private static void validateStateInvariants(
            long expectedAmountPaise,
            Long collectedAmountPaise,
            CodCollectionStatus status,
            CodCollectionSource source,
            String evidence,
            Instant collectedAt,
            String collectedBy,
            String remittanceRef,
            Instant reconciledAt,
            String reconciledBy,
            String failureReason,
            String returnReason) {
        switch (status) {
            case DUE -> {
                requireAllNull(
                        "DUE",
                        collectedAmountPaise,
                        source,
                        evidence,
                        collectedAt,
                        collectedBy,
                        remittanceRef,
                        reconciledAt,
                        reconciledBy,
                        failureReason,
                        returnReason);
            }
            case COLLECTED ->
                validateCollectedFields(
                        expectedAmountPaise,
                        collectedAmountPaise,
                        source,
                        evidence,
                        collectedAt,
                        collectedBy,
                        remittanceRef,
                        reconciledAt,
                        reconciledBy,
                        failureReason,
                        returnReason);
            case RECONCILED ->
                validateReconciledFields(
                        expectedAmountPaise,
                        collectedAmountPaise,
                        source,
                        evidence,
                        collectedAt,
                        collectedBy,
                        remittanceRef,
                        reconciledAt,
                        reconciledBy,
                        failureReason,
                        returnReason);
            case FAILED ->
                validateFailedFields(
                        collectedAmountPaise,
                        source,
                        evidence,
                        collectedAt,
                        collectedBy,
                        remittanceRef,
                        reconciledAt,
                        reconciledBy,
                        failureReason,
                        returnReason);
            case RETURNED ->
                validateReturnedFields(
                        expectedAmountPaise,
                        collectedAmountPaise,
                        source,
                        evidence,
                        collectedAt,
                        collectedBy,
                        remittanceRef,
                        reconciledAt,
                        reconciledBy,
                        failureReason,
                        returnReason);
        }
    }

    private static void validateCollectedFields(
            long expectedAmountPaise,
            Long collectedAmountPaise,
            CodCollectionSource source,
            String evidence,
            Instant collectedAt,
            String collectedBy,
            String remittanceRef,
            Instant reconciledAt,
            String reconciledBy,
            String failureReason,
            String returnReason) {
        if (collectedAmountPaise == null || collectedAmountPaise != expectedAmountPaise) {
            throw new IllegalArgumentException("COLLECTED requires collectedAmountPaise == expectedAmountPaise");
        }
        requireNonNullAll("COLLECTED", source, evidence, collectedAt, collectedBy);
        requireAllNull("COLLECTED", remittanceRef, reconciledAt, reconciledBy, failureReason, returnReason);
    }

    private static void validateReconciledFields(
            long expectedAmountPaise,
            Long collectedAmountPaise,
            CodCollectionSource source,
            String evidence,
            Instant collectedAt,
            String collectedBy,
            String remittanceRef,
            Instant reconciledAt,
            String reconciledBy,
            String failureReason,
            String returnReason) {
        if (collectedAmountPaise == null || collectedAmountPaise != expectedAmountPaise) {
            throw new IllegalArgumentException("RECONCILED requires collectedAmountPaise == expectedAmountPaise");
        }
        requireNonNullAll(
                "RECONCILED", source, evidence, collectedAt, collectedBy, remittanceRef, reconciledAt, reconciledBy);
        requireAllNull("RECONCILED", failureReason, returnReason);
        if (reconciledAt.isBefore(collectedAt)) {
            throw new IllegalArgumentException("reconciledAt cannot precede collectedAt");
        }
    }

    private static void validateFailedFields(
            Long collectedAmountPaise,
            CodCollectionSource source,
            String evidence,
            Instant collectedAt,
            String collectedBy,
            String remittanceRef,
            Instant reconciledAt,
            String reconciledBy,
            String failureReason,
            String returnReason) {
        if (failureReason == null || failureReason.isBlank()) {
            throw new IllegalArgumentException("FAILED requires failureReason");
        }
        requireAllNull(
                "FAILED",
                collectedAmountPaise,
                source,
                evidence,
                collectedAt,
                collectedBy,
                remittanceRef,
                reconciledAt,
                reconciledBy,
                returnReason);
    }

    private static void validateReturnedFields(
            long expectedAmountPaise,
            Long collectedAmountPaise,
            CodCollectionSource source,
            String evidence,
            Instant collectedAt,
            String collectedBy,
            String remittanceRef,
            Instant reconciledAt,
            String reconciledBy,
            String failureReason,
            String returnReason) {
        if (returnReason == null || returnReason.isBlank()) {
            throw new IllegalArgumentException("RETURNED requires returnReason");
        }
        requireAllNull("RETURNED", remittanceRef, reconciledAt, reconciledBy, failureReason);
        if (collectedAmountPaise != null) {
            if (collectedAmountPaise != expectedAmountPaise) {
                throw new IllegalArgumentException(
                        "RETURNED with collected cash requires collectedAmountPaise == expectedAmountPaise");
            }
            requireNonNullAll("RETURNED", source, evidence, collectedAt, collectedBy);
        } else {
            requireAllNull("RETURNED", source, evidence, collectedAt, collectedBy);
        }
    }

    private static void requireAllNull(String state, Object... values) {
        for (Object value : values) {
            if (value != null) {
                throw new IllegalArgumentException("Unexpected non-null field in COD collection state " + state);
            }
        }
    }

    private static void requireNonNullAll(String state, Object... values) {
        for (Object value : values) {
            if (value == null) {
                throw new IllegalArgumentException("Missing required field for COD collection state " + state);
            }
        }
    }
}
