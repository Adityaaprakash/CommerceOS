package com.commerceos.payments.application;

import com.commerceos.payments.domain.PaymentConnectionStatus;
import com.commerceos.payments.domain.PaymentConnectionValidationStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Strictly TEST-mode payment initiation port exported by {@code payments} for isolated merchant
 * onboarding verification. Never decrypts or invokes {@code LIVE} payment credentials.
 */
public interface TestPaymentInitiationPort {

    Optional<ConnectionReadinessSummary> findTestConnectionSummary(UUID tenantId);

    boolean hasVerifiedLiveConnection(UUID tenantId);

    TestPaymentOutcome initiateTestOrderPayment(
            UUID tenantId, UUID orderId, long amountPaise, String currency, String receipt);

    record ConnectionReadinessSummary(
            UUID connectionId,
            String connectionRef,
            String keyIdMasked,
            PaymentConnectionStatus status,
            PaymentConnectionValidationStatus validationStatus,
            Instant lastValidatedAt,
            Instant updatedAt) {}

    record TestPaymentOutcome(
            boolean succeeded,
            UUID attemptId,
            String providerOrderId,
            UUID connectionId,
            String connectionRef,
            String safeFailureCode,
            String safeFailureReason) {}
}
