package com.commerceos.payments.application;

import com.commerceos.payments.domain.PaymentAttempt;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;

/**
 * Storefront checkout payment initiation, verification, and callback contracts strictly
 * excluding gateway key secrets, webhook secrets, encryption metadata, and lease internals.
 */
public final class PaymentDtos {

    private PaymentDtos() {}

    public record InitiatePaymentRequest(String checkoutChannel) {
        public InitiatePaymentRequest() {
            this("RAZORPAY_HOSTED");
        }
    }

    public record PaymentAttemptResponse(
            UUID attemptId,
            UUID orderId,
            String connectionRef,
            PaymentProvider provider,
            PaymentMode mode,
            int attemptNumber,
            String localOperationKey,
            String providerOrderId,
            String publicKeyId,
            long expectedAmountPaise,
            String currency,
            PaymentAttemptState state,
            PaymentOutcomeUncertainty outcomeUncertainty,
            String providerPaymentId,
            String providerPaymentStatus,
            boolean signatureVerified,
            Instant expiresAt,
            boolean reusedExistingAttempt,
            boolean idempotentReplay) {

        public static PaymentAttemptResponse fromAttempt(
                PaymentAttempt attempt, String publicKeyId, boolean reused, boolean idempotentReplay) {
            return new PaymentAttemptResponse(
                    attempt.id(),
                    attempt.orderId(),
                    attempt.connectionRef(),
                    attempt.provider(),
                    attempt.mode(),
                    attempt.attemptNumber(),
                    attempt.localOperationKey(),
                    attempt.providerOrderId(),
                    publicKeyId,
                    attempt.expectedAmountPaise(),
                    attempt.currency(),
                    attempt.state(),
                    attempt.outcomeUncertainty(),
                    attempt.providerPaymentId(),
                    attempt.providerPaymentStatus(),
                    attempt.signatureVerified(),
                    attempt.expiresAt(),
                    reused,
                    idempotentReplay);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record VerifyPaymentRequest(
            @NotNull(message = "attemptId is required.") UUID attemptId,

            @NotBlank(message = "razorpayOrderId is required.") @Size(max = 128)
            String razorpayOrderId,

            @NotBlank(message = "razorpayPaymentId is required.") @Size(max = 128)
            String razorpayPaymentId,

            @NotBlank(message = "razorpaySignature is required.") @Size(min = 64, max = 64)
            String razorpaySignature) {

        @Override
        public String toString() {
            return "VerifyPaymentRequest[attemptId=" + attemptId + ", signature=REDACTED]";
        }
    }

    public record PaymentVerificationResponse(
            UUID attemptId,
            UUID orderId,
            PaymentAttemptState state,
            boolean signatureVerified,
            String providerOrderId,
            String providerPaymentId,
            String providerPaymentStatus,
            boolean paymentCaptured,
            boolean orderConfirmedByVerification,
            long expectedAmountPaise,
            String currency,
            Instant verifiedAt) {}
}
