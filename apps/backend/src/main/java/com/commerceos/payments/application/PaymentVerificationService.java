package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.payments.application.PaymentCaptureProcessor.CaptureProcessingResult;
import com.commerceos.payments.application.PaymentCaptureProcessor.ProcessPaymentObservationCommand;
import com.commerceos.payments.application.PaymentDtos.PaymentVerificationResponse;
import com.commerceos.payments.application.PaymentDtos.VerifyPaymentRequest;
import com.commerceos.payments.application.PaymentProviderPort.FetchOrderPaymentsOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FetchPaymentOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.PaymentAttempt;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionSource;
import com.commerceos.payments.domain.PaymentTransactionType;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.persistence.PaymentAttemptJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.MultiValueMap;

/**
 * Authoritative server-side Razorpay signature verification, gateway payment inspection, and
 * open-redirect-safe {@code 303 See Other} callback processor. Strictly records gateway observation
 * without confirming inventory or transitioning {@code orders.status} to {@code CONFIRMED}
 * (reserved for Phase 6C).
 */
@Service
public class PaymentVerificationService {

    private final TenantTransactionExecutor tenantTxExecutor;
    private final TenantDirectory tenantDirectory;
    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final PaymentConnectionJdbcRepository connectionRepository;
    private final PaymentAttemptJdbcRepository attemptRepository;
    private final PaymentEnvelopeCryptoService cryptoService;
    private final PaymentProviderPort providerPort;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final PaymentCaptureProcessor captureProcessor;
    private final PaymentProperties properties;
    private final PublicRateLimiter rateLimiter;
    private final AuditRecorder auditRecorder;

    public PaymentVerificationService(
            TenantTransactionExecutor tenantTxExecutor,
            TenantDirectory tenantDirectory,
            OrderPaymentAccessPort orderPaymentAccessPort,
            PaymentConnectionJdbcRepository connectionRepository,
            PaymentAttemptJdbcRepository attemptRepository,
            PaymentEnvelopeCryptoService cryptoService,
            PaymentProviderPort providerPort,
            PaymentTransactionJdbcRepository transactionRepository,
            PaymentCaptureProcessor captureProcessor,
            PaymentProperties properties,
            PublicRateLimiter rateLimiter,
            AuditRecorder auditRecorder) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.attemptRepository = Objects.requireNonNull(attemptRepository, "attemptRepository must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.providerPort = Objects.requireNonNull(providerPort, "providerPort must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.captureProcessor = Objects.requireNonNull(captureProcessor, "captureProcessor must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
    }

    public PaymentVerificationResponse verifyCheckoutPaymentHttp(
            AuthenticatedActor actor, UUID tenantId, VerifyPaymentRequest request, HttpServletRequest httpRequest) {
        enforceRateLimit("payments:verify", tenantId, httpRequest);
        List<String> guestTokens = orderPaymentAccessPort.readGuestOrderTokens(httpRequest);
        return verifyCheckoutPayment(actor, tenantId, guestTokens, request);
    }

    public PaymentVerificationResponse verifyCheckoutPayment(
            AuthenticatedActor actor, UUID tenantId, List<String> rawGuestOrderTokens, VerifyPaymentRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        return verifySignedPaymentCore(
                tenantId,
                request.attemptId(),
                request.razorpayOrderId().trim(),
                request.razorpayPaymentId().trim(),
                request.razorpaySignature().trim(),
                true,
                actor,
                rawGuestOrderTokens);
    }

    public URI handleCallbackHttp(
            UUID tenantId,
            String trustedCanonicalOrigin,
            UUID attemptId,
            MultiValueMap<String, String> formParams,
            HttpServletRequest httpRequest) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(attemptId, "attemptId must not be null");
        String validatedOrigin = validateTrustedOrigin(trustedCanonicalOrigin);
        enforceRateLimit("payments:callback", tenantId, httpRequest);

        String signature = firstTrimmed(formParams, "razorpay_signature");
        String paymentId = firstTrimmed(formParams, "razorpay_payment_id");
        String providerOrderId = firstTrimmed(formParams, "razorpay_order_id");
        String errorCode = firstTrimmed(formParams, "error[code]");

        if (signature != null || paymentId != null || providerOrderId != null) {
            PaymentVerificationResponse verified = verifySignedPaymentCore(
                    tenantId, attemptId, providerOrderId, paymentId, signature, false, null, List.of());
            String statusSlug = mapStateToQueryStatus(verified.state());
            return buildFixedRedirect(validatedOrigin, verified.orderId(), verified.attemptId(), statusSlug);
        }

        if (errorCode != null) {
            PaymentAttempt attempt = handleFailureCallback(
                    tenantId, attemptId, formParams, firstTrimmed(formParams, "error[metadata][order_id]"));
            return buildFixedRedirect(validatedOrigin, attempt.orderId(), attempt.id(), "failed");
        }

        throw CommerceOsException.of(
                ApiErrorCode.PAYMENT_VERIFICATION_FAILED,
                "Payment callback payload did not include a verifiable Razorpay result.");
    }

    private PaymentVerificationResponse verifySignedPaymentCore(
            UUID tenantId,
            UUID attemptId,
            String suppliedOrderId,
            String suppliedPaymentId,
            String suppliedSignature,
            boolean enforceOrderOwnership,
            AuthenticatedActor actor,
            List<String> rawGuestOrderTokens) {
        if (suppliedOrderId == null || suppliedPaymentId == null || suppliedSignature == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED, "Missing required Razorpay verification fields.");
        }

        LoadedAttemptPlan loaded = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> loadForVerificationInTx(
                        tenantId,
                        attemptId,
                        suppliedOrderId,
                        suppliedPaymentId,
                        enforceOrderOwnership,
                        actor,
                        rawGuestOrderTokens));

        if (loaded.idempotentReplay() != null) {
            return loaded.idempotentReplay();
        }
        assertOutsideTransaction();

        PaymentAttempt attempt = loaded.attempt();
        if (!PaymentProviderPort.verifyRazorpayPaymentSignature(
                loaded.credentials().keySecret(), attempt.providerOrderId(), suppliedPaymentId, suppliedSignature)) {
            recordFailureAudit(tenantId, attempt, "INVALID_SIGNATURE", "HMAC-SHA256 mismatch");
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED, "Payment signature verification failed.");
        }

        ProviderPaymentSummary gatewayPayment = fetchAndValidateGatewayPayment(loaded, suppliedPaymentId);
        PaymentAttemptState targetState = resolveObservedState(gatewayPayment);
        if (targetState == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED,
                    "Gateway payment status is not verifiable: " + gatewayPayment.status());
        }

        CaptureProcessingResult processed = captureProcessor.processObservation(new ProcessPaymentObservationCommand(
                tenantId,
                loaded.connection().id(),
                attempt.id(),
                attempt.providerOrderId(),
                gatewayPayment.providerPaymentId(),
                gatewayPayment.status(),
                gatewayPayment.captured(),
                gatewayPayment.amountPaise(),
                gatewayPayment.currency(),
                loaded.connection().externalAccountId(),
                attempt.mode(),
                true,
                PaymentTransactionSource.VERIFY_API,
                null,
                gatewayPayment.safeErrorCode(),
                gatewayPayment.safeErrorDescription(),
                null,
                actor != null ? ActorType.SHOPPER : ActorType.SYSTEM,
                actor != null && actor.userId() != null ? actor.userId().toString() : "shopper-payment-verify",
                MDC.get("correlationId")));

        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            recordVerificationAudit(tenantId, processed.attempt(), AuditResult.SUCCESS, dbNow);
            return null;
        });
        return toResponse(processed.attempt(), processed.orderConfirmed());
    }

    private LoadedAttemptPlan loadForVerificationInTx(
            UUID tenantId,
            UUID attemptId,
            String suppliedOrderId,
            String suppliedPaymentId,
            boolean enforceOrderOwnership,
            AuthenticatedActor actor,
            List<String> rawGuestOrderTokens) {
        requireTenantNotSuspended(tenantId, false);
        PaymentAttempt attempt = attemptRepository
                .findById(tenantId, attemptId)
                .orElseThrow(() -> CommerceOsException.notFound("Payment attempt was not found."));

        if (enforceOrderOwnership) {
            orderPaymentAccessPort.authorizeAndInspectForPayment(
                    actor, tenantId, attempt.orderId(), rawGuestOrderTokens, Duration.ZERO, false);
        }

        if (attempt.providerOrderId() == null || attempt.providerOrderId().isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Payment attempt does not have a provisioned gateway order ID.");
        }
        if (!attempt.providerOrderId().equals(suppliedOrderId)) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED,
                    "Razorpay order ID does not match the initiated payment attempt.");
        }

        PaymentVerificationResponse replay = checkIdempotentVerificationReplay(tenantId, attempt, suppliedPaymentId);
        if (replay != null) {
            return new LoadedAttemptPlan(attempt, null, null, replay);
        }
        if (attempt.state() == PaymentAttemptState.EXPIRED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Payment attempt expired before verification.");
        }

        PaymentConnection connection = loadVerifiedAccountConnection(tenantId, attempt);
        PaymentCredentialsPayload creds = decryptCredentials(tenantId, connection);
        return new LoadedAttemptPlan(attempt, connection, creds, null);
    }

    private ProviderPaymentSummary fetchAndValidateGatewayPayment(LoadedAttemptPlan loaded, String paymentId) {
        PaymentAttempt attempt = loaded.attempt();
        FetchPaymentOutcome outcome = providerPort.fetchPayment(attempt.mode(), loaded.credentials(), paymentId);
        if (outcome instanceof FetchPaymentOutcome.NotFound) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED, "Payment was not found on gateway for verification.");
        }
        if (outcome instanceof FetchPaymentOutcome.LookupFailed failed) {
            throw CommerceOsException.of(
                    ApiErrorCode.PROVIDER_UNAVAILABLE, "Unable to verify payment with gateway: " + failed.safeCode());
        }
        ProviderPaymentSummary payment = ((FetchPaymentOutcome.Found) outcome).payment();
        if (!attempt.providerOrderId().equals(payment.providerOrderId())
                || payment.amountPaise() != attempt.expectedAmountPaise()
                || !attempt.currency().equalsIgnoreCase(payment.currency())) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED,
                    "Gateway payment details do not match order attempt amount, currency, or order ID.");
        }
        return payment;
    }

    private PaymentAttempt handleFailureCallback(
            UUID tenantId, UUID attemptId, MultiValueMap<String, String> formParams, String metadataOrderId) {
        FailureContext ctx = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            requireTenantNotSuspended(tenantId, false);
            PaymentAttempt attempt = attemptRepository
                    .findById(tenantId, attemptId)
                    .orElseThrow(() -> CommerceOsException.notFound("Payment attempt was not found."));
            if (metadataOrderId != null
                    && attempt.providerOrderId() != null
                    && !attempt.providerOrderId().equals(metadataOrderId)) {
                throw CommerceOsException.of(
                        ApiErrorCode.PAYMENT_VERIFICATION_FAILED,
                        "Callback failure metadata order ID mismatches attempt.");
            }
            PaymentConnection conn = loadVerifiedAccountConnection(tenantId, attempt);
            return new FailureContext(attempt, decryptCredentials(tenantId, conn));
        });

        String metadataPaymentId = firstTrimmed(formParams, "error[metadata][payment_id]");
        PaymentAttempt attempt = ctx.attempt();
        if (attempt.providerOrderId() != null && attempt.state() == PaymentAttemptState.PENDING) {
            assertOutsideTransaction();
            Optional<ProviderPaymentSummary> failedPayment = findConfirmedFailedGatewayPayment(ctx, metadataPaymentId);
            if (failedPayment.isPresent()) {
                ProviderPaymentSummary fp = failedPayment.get();
                tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                    PaymentAttempt locked = attemptRepository
                            .lockByIdForUpdate(tenantId, attempt.id())
                            .orElse(null);
                    if (locked != null && locked.state() == PaymentAttemptState.PENDING) {
                        Instant dbNow = connectionRepository.dbClockNow(tenantId);
                        attemptRepository.recordVerificationObservation(
                                tenantId,
                                locked.id(),
                                locked.version(),
                                PaymentAttemptState.FAILED,
                                fp.providerPaymentId(),
                                fp.status(),
                                false,
                                null,
                                SafeMetadataSanitizer.sanitizeSummary(fp.safeErrorCode(), 64),
                                SafeMetadataSanitizer.sanitizeSummary(fp.safeErrorDescription(), 255),
                                dbNow);
                    }
                    return null;
                });
            }
        }
        return attempt;
    }

    private Optional<ProviderPaymentSummary> findConfirmedFailedGatewayPayment(
            FailureContext ctx, String metadataPaymentId) {
        FetchOrderPaymentsOutcome outcome = providerPort.fetchPaymentsForOrder(
                ctx.attempt().mode(), ctx.creds(), ctx.attempt().providerOrderId());
        if (!(outcome instanceof FetchOrderPaymentsOutcome.Found found)) {
            return Optional.empty();
        }
        boolean hasAuthorizedOrCaptured = found.payments().stream()
                .anyMatch(p -> p.captured()
                        || "captured".equalsIgnoreCase(p.status())
                        || "authorized".equalsIgnoreCase(p.status()));
        if (hasAuthorizedOrCaptured) {
            return Optional.empty();
        }
        return found.payments().stream()
                .filter(p -> "failed".equalsIgnoreCase(p.status()))
                .filter(p -> metadataPaymentId == null || metadataPaymentId.equals(p.providerPaymentId()))
                .findFirst();
    }

    private static PaymentAttemptState resolveObservedState(ProviderPaymentSummary payment) {
        if (payment.captured() || "captured".equalsIgnoreCase(payment.status())) {
            return PaymentAttemptState.CAPTURED;
        }
        if ("authorized".equalsIgnoreCase(payment.status())) {
            return PaymentAttemptState.AUTHORIZED;
        }
        if ("failed".equalsIgnoreCase(payment.status())) {
            return PaymentAttemptState.FAILED;
        }
        return null;
    }

    private PaymentVerificationResponse checkIdempotentVerificationReplay(
            UUID tenantId, PaymentAttempt attempt, String suppliedPaymentId) {
        if ((attempt.state() == PaymentAttemptState.AUTHORIZED || attempt.state() == PaymentAttemptState.CAPTURED)
                && attempt.signatureVerified()) {
            if (attempt.providerPaymentId() != null
                    && attempt.providerPaymentId().equals(suppliedPaymentId)) {
                if (attempt.state() == PaymentAttemptState.AUTHORIZED) {
                    return toResponse(attempt, false);
                }
                Optional<PaymentTransaction> txOpt = transactionRepository.findByDedupKey(
                        tenantId, attempt.connectionId(), suppliedPaymentId, PaymentTransactionType.CAPTURE);
                if (txOpt.isPresent()
                        && txOpt.get().commercialStatus() != CommercialProcessingStatus.PENDING_PROCESSING) {
                    return toResponse(attempt, txOpt.get().commercialStatus().isOrderConfirmed());
                }
                return null;
            }
            throw CommerceOsException.conflict(
                    "Payment attempt is already verified with a different provider payment ID.");
        }
        return null;
    }

    private static PaymentVerificationResponse toResponse(
            PaymentAttempt attempt, boolean orderConfirmedByVerification) {
        return new PaymentVerificationResponse(
                attempt.id(),
                attempt.orderId(),
                attempt.state(),
                attempt.signatureVerified(),
                attempt.providerOrderId(),
                attempt.providerPaymentId(),
                attempt.providerPaymentStatus(),
                attempt.state() == PaymentAttemptState.CAPTURED,
                orderConfirmedByVerification,
                attempt.expectedAmountPaise(),
                attempt.currency(),
                attempt.verifiedAt());
    }

    private void requireTenantNotSuspended(UUID tenantId, boolean lockForUpdate) {
        TenantRecord tenant = (lockForUpdate
                        ? tenantDirectory.lockTenantForAuthorization(tenantId)
                        : tenantDirectory.findTenantById(tenantId))
                .orElseThrow(() -> CommerceOsException.notFound("Storefront tenant was not found."));
        if (tenant.status() == TenantStatus.SUSPENDED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANT_SUSPENDED, "Storefront tenant cannot verify payments right now.");
        }
    }

    private PaymentConnection loadVerifiedAccountConnection(UUID tenantId, PaymentAttempt attempt) {
        PaymentConnection connection = connectionRepository
                .findById(tenantId, attempt.connectionId())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.PAYMENT_CONNECTION_UNAVAILABLE, "Payment connection for attempt was not found."));
        if (attempt.expectedExternalAccountId() != null
                && !attempt.expectedExternalAccountId().equals(connection.externalAccountId())) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED,
                    "Connected Razorpay merchant account changed after attempt initiation.");
        }
        return connection;
    }

    private PaymentCredentialsPayload decryptCredentials(UUID tenantId, PaymentConnection connection) {
        return cryptoService.decryptCredentials(
                tenantId,
                connection.id(),
                connection.credentialVersion(),
                connection.webhookSecretVersion(),
                connection.mode(),
                connection.encryptedCredentials(),
                connection.encryptedWebhookSecret());
    }

    private void recordVerificationAudit(UUID tenantId, PaymentAttempt attempt, AuditResult result, Instant now) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("orderId", attempt.orderId().toString());
        meta.put("attemptId", attempt.id().toString());
        meta.put("state", attempt.state().name());
        meta.put("signatureVerified", attempt.signatureVerified());
        meta.put("providerOrderId", attempt.providerOrderId());
        meta.put("providerPaymentId", attempt.providerPaymentId());
        meta.put("providerPaymentStatus", attempt.providerPaymentStatus());
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "shopper-payment-verify",
                ActorType.SHOPPER,
                null,
                "PAYMENT_ATTEMPT_VERIFIED_" + attempt.state().name(),
                "payment_attempt:" + attempt.id(),
                result,
                meta,
                now,
                MDC.get("correlationId")));
    }

    private void recordFailureAudit(UUID tenantId, PaymentAttempt attempt, String code, String reason) {
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("orderId", attempt.orderId().toString());
            meta.put("attemptId", attempt.id().toString());
            meta.put("failureCode", SafeMetadataSanitizer.sanitizeSummary(code, 64));
            meta.put("failureReason", SafeMetadataSanitizer.sanitizeSummary(reason, 128));
            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    "shopper-payment-verify",
                    ActorType.SHOPPER,
                    null,
                    "PAYMENT_ATTEMPT_VERIFICATION_REJECTED",
                    "payment_attempt:" + attempt.id(),
                    AuditResult.FAILURE,
                    meta,
                    dbNow,
                    MDC.get("correlationId")));
            return null;
        });
    }

    private void enforceRateLimit(String bucket, UUID tenantId, HttpServletRequest request) {
        if (request == null) {
            return;
        }
        rateLimiter.checkTenantIpLimit(
                bucket,
                tenantId,
                request,
                properties.rateLimit().maxRequestsPerIp(),
                properties.rateLimit().window(),
                properties.rateLimit().outagePolicy());
    }

    private static String validateTrustedOrigin(String rawOrigin) {
        if (rawOrigin == null || rawOrigin.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Verified storefront canonical origin is unavailable.");
        }
        URI parsed = URI.create(rawOrigin.trim());
        String scheme = parsed.getScheme();
        if (scheme == null
                || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
                || parsed.getHost() == null
                || parsed.getHost().isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Verified storefront canonical origin is invalid.");
        }
        String normalized = rawOrigin.trim();
        return normalized.endsWith("/") ? normalized.substring(0, normalized.length() - 1) : normalized;
    }

    private static URI buildFixedRedirect(String trustedOrigin, UUID orderId, UUID attemptId, String paymentStatus) {
        return URI.create(trustedOrigin
                + "/checkout/confirmation?orderId="
                + orderId
                + "&attemptId="
                + attemptId
                + "&paymentStatus="
                + paymentStatus);
    }

    private static String mapStateToQueryStatus(PaymentAttemptState state) {
        return switch (state) {
            case CAPTURED -> "captured";
            case AUTHORIZED -> "authorized";
            default -> "failed";
        };
    }

    private static String firstTrimmed(MultiValueMap<String, String> params, String key) {
        if (params == null) {
            return null;
        }
        String val = params.getFirst(key);
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    private static void assertOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "External payment provider verification I/O must never run inside an active transaction");
        }
    }

    private record LoadedAttemptPlan(
            PaymentAttempt attempt,
            PaymentConnection connection,
            PaymentCredentialsPayload credentials,
            PaymentVerificationResponse idempotentReplay) {}

    private record FailureContext(PaymentAttempt attempt, PaymentCredentialsPayload creds) {}
}
