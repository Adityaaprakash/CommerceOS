package com.commerceos.payments.application;

import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Provider-agnostic gateway port isolating Razorpay SDK/HTTP contracts inside {@code payments}
 * adapter boundaries and separating definitive rejections from timeout ambiguity.
 */
public interface PaymentProviderPort {

    Pattern HEX64 = Pattern.compile("^[0-9a-fA-F]{64}$");

    CreateOrderOutcome createOrder(CreateProviderOrderCommand command);

    FindOrdersOutcome findOrdersByReceipt(PaymentMode mode, PaymentCredentialsPayload credentials, String receipt);

    FetchPaymentOutcome fetchPayment(PaymentMode mode, PaymentCredentialsPayload credentials, String providerPaymentId);

    FetchOrderPaymentsOutcome fetchPaymentsForOrder(
            PaymentMode mode, PaymentCredentialsPayload credentials, String providerOrderId);

    /**
     * Verifies standard Razorpay checkout HMAC-SHA256 signature computed strictly over
     * {@code trustedProviderOrderId + "|" + providerPaymentId} using constant-time comparison.
     */
    static boolean verifyRazorpayPaymentSignature(
            String keySecret, String trustedProviderOrderId, String providerPaymentId, String providedSignatureHex) {
        if (keySecret == null
                || keySecret.isBlank()
                || trustedProviderOrderId == null
                || trustedProviderOrderId.isBlank()
                || providerPaymentId == null
                || providerPaymentId.isBlank()
                || providedSignatureHex == null) {
            return false;
        }
        String trimmedSig = providedSignatureHex.trim();
        if (!HEX64.matcher(trimmedSig).matches()) {
            return false;
        }
        String message = trustedProviderOrderId + "|" + providerPaymentId;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keySecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expectedBytes = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            byte[] actualBytes = HexFormat.of().parseHex(trimmedSig.toLowerCase(Locale.ROOT));
            return MessageDigest.isEqual(expectedBytes, actualBytes);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            return false;
        }
    }

    record CreateProviderOrderCommand(
            UUID tenantId,
            UUID orderId,
            UUID attemptId,
            PaymentMode mode,
            PaymentCredentialsPayload credentials,
            long amountPaise,
            String currency,
            String receipt) {

        public CreateProviderOrderCommand {
            Objects.requireNonNull(tenantId, "tenantId must not be null");
            Objects.requireNonNull(orderId, "orderId must not be null");
            Objects.requireNonNull(attemptId, "attemptId must not be null");
            Objects.requireNonNull(mode, "mode must not be null");
            Objects.requireNonNull(credentials, "credentials must not be null");
            Objects.requireNonNull(currency, "currency must not be null");
            Objects.requireNonNull(receipt, "receipt must not be null");
        }
    }

    sealed interface CreateOrderOutcome
            permits CreateOrderOutcome.Created,
                    CreateOrderOutcome.DefinitiveRejection,
                    CreateOrderOutcome.AmbiguousFailure {

        record Created(String providerOrderId, long amountPaise, String currency, String receipt, String status)
                implements CreateOrderOutcome {}

        record DefinitiveRejection(String safeCode, String safeReason) implements CreateOrderOutcome {}

        record AmbiguousFailure(PaymentOutcomeUncertainty uncertainty, String safeCode, String safeReason)
                implements CreateOrderOutcome {}
    }

    record ProviderOrderSummary(
            String providerOrderId, long amountPaise, String currency, String receipt, String status) {}

    sealed interface FindOrdersOutcome permits FindOrdersOutcome.Found, FindOrdersOutcome.LookupFailed {

        record Found(List<ProviderOrderSummary> items) implements FindOrdersOutcome {}

        record LookupFailed(String safeCode, String safeReason) implements FindOrdersOutcome {}
    }

    record ProviderPaymentSummary(
            String providerPaymentId,
            String providerOrderId,
            long amountPaise,
            String currency,
            String status,
            boolean captured,
            String safeErrorCode,
            String safeErrorDescription) {}

    sealed interface FetchPaymentOutcome
            permits FetchPaymentOutcome.Found, FetchPaymentOutcome.NotFound, FetchPaymentOutcome.LookupFailed {

        record Found(ProviderPaymentSummary payment) implements FetchPaymentOutcome {}

        record NotFound() implements FetchPaymentOutcome {}

        record LookupFailed(String safeCode, String safeReason) implements FetchPaymentOutcome {}
    }

    sealed interface FetchOrderPaymentsOutcome
            permits FetchOrderPaymentsOutcome.Found, FetchOrderPaymentsOutcome.LookupFailed {

        record Found(List<ProviderPaymentSummary> payments) implements FetchOrderPaymentsOutcome {}

        record LookupFailed(String safeCode, String safeReason) implements FetchOrderPaymentsOutcome {}
    }
}
