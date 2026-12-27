package com.commerceos.payments.application;

import com.commerceos.payments.application.PaymentProviderPort.CreateOrderOutcome;
import com.commerceos.payments.application.PaymentProviderPort.CreateProviderOrderCommand;
import com.commerceos.payments.domain.PaymentAttempt;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentConnectionStatus;
import com.commerceos.payments.domain.PaymentConnectionValidationStatus;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.internal.persistence.PaymentAttemptJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Isolated TEST-only Razorpay order initiation adapter keeping external provider HTTP calls
 * strictly outside database transactions and refusing {@code LIVE} credentials unconditionally.
 */
@Service
public class DefaultTestPaymentInitiationService implements TestPaymentInitiationPort {

    private final TenantTransactionExecutor tenantTxExecutor;
    private final PaymentConnectionJdbcRepository connectionRepository;
    private final PaymentAttemptJdbcRepository attemptRepository;
    private final PaymentEnvelopeCryptoService cryptoService;
    private final PaymentProviderPort providerPort;

    public DefaultTestPaymentInitiationService(
            TenantTransactionExecutor tenantTxExecutor,
            PaymentConnectionJdbcRepository connectionRepository,
            PaymentAttemptJdbcRepository attemptRepository,
            PaymentEnvelopeCryptoService cryptoService,
            PaymentProviderPort providerPort) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.attemptRepository = Objects.requireNonNull(attemptRepository, "attemptRepository must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.providerPort = Objects.requireNonNull(providerPort, "providerPort must not be null");
    }

    @Override
    public Optional<ConnectionReadinessSummary> findTestConnectionSummary(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> connectionRepository
                        .findActiveByTenantProviderAndMode(tenantId, PaymentProvider.RAZORPAY, PaymentMode.TEST)
                        .map(c -> new ConnectionReadinessSummary(
                                c.id(),
                                c.connectionRef(),
                                c.keyIdMasked(),
                                c.status(),
                                c.validationStatus(),
                                c.lastValidatedAt(),
                                c.updatedAt())));
    }

    @Override
    public boolean hasVerifiedLiveConnection(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> connectionRepository
                        .findActiveByTenantProviderAndMode(tenantId, PaymentProvider.RAZORPAY, PaymentMode.LIVE)
                        .filter(c -> c.status() == PaymentConnectionStatus.ACTIVE
                                && c.validationStatus() == PaymentConnectionValidationStatus.VERIFIED)
                        .isPresent());
    }

    @Override
    public TestPaymentOutcome initiateTestOrderPayment(
            UUID tenantId, UUID orderId, long amountPaise, String currency, String receipt) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("TEST payment provider HTTP I/O must run outside DB transactions.");
        }
        if (amountPaise <= 0) {
            throw new IllegalArgumentException("amountPaise must be positive");
        }
        PreparedTestAttempt prepared = prepareAttemptInTx(tenantId, orderId, amountPaise, currency);
        CreateOrderOutcome outcome = providerPort.createOrder(new CreateProviderOrderCommand(
                tenantId,
                orderId,
                prepared.attemptId(),
                PaymentMode.TEST,
                prepared.credentials(),
                amountPaise,
                currency,
                prepared.localOpKey()));
        return finalizeAttemptInTx(tenantId, prepared, outcome);
    }

    private PreparedTestAttempt prepareAttemptInTx(UUID tenantId, UUID orderId, long amountPaise, String currency) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            PaymentConnection conn = connectionRepository
                    .lockActiveByTenantProviderAndModeForUpdate(tenantId, PaymentProvider.RAZORPAY, PaymentMode.TEST)
                    .orElseThrow(() -> CommerceOsException.conflict(
                            "An active verified TEST Razorpay connection is required before running test checkout."));
            if (conn.mode() != PaymentMode.TEST) {
                throw new IllegalStateException("Refusing non-TEST connection inside TestPaymentInitiationPort.");
            }
            if (conn.validationStatus() != PaymentConnectionValidationStatus.VERIFIED) {
                throw CommerceOsException.conflict(
                        "Verify your TEST Razorpay connection on /payments before running test checkout.");
            }
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            PaymentCredentialsPayload creds = cryptoService.decryptCredentials(
                    tenantId,
                    conn.id(),
                    conn.credentialVersion(),
                    conn.webhookSecretVersion(),
                    PaymentMode.TEST,
                    conn.encryptedCredentials(),
                    conn.encryptedWebhookSecret());
            UUID attemptId = UUID.randomUUID();
            String leaseOwner = "onb-test-" + attemptId;
            String localOpKey = "tchk_" + orderId.toString().replace("-", "");
            attemptRepository.insert(buildInitiatingAttempt(
                    attemptId, tenantId, orderId, conn, localOpKey, leaseOwner, amountPaise, currency, dbNow));
            return new PreparedTestAttempt(attemptId, conn.id(), conn.connectionRef(), localOpKey, leaseOwner, creds);
        });
    }

    private TestPaymentOutcome finalizeAttemptInTx(
            UUID tenantId, PreparedTestAttempt prepared, CreateOrderOutcome outcome) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            return switch (outcome) {
                case CreateOrderOutcome.Created created -> {
                    attemptRepository.completeInitiationWithLeaseFence(
                            tenantId,
                            prepared.attemptId(),
                            prepared.leaseOwner(),
                            1L,
                            PaymentAttemptState.PENDING,
                            PaymentOutcomeUncertainty.NONE,
                            created.providerOrderId(),
                            true,
                            0,
                            null,
                            null,
                            dbNow);
                    yield new TestPaymentOutcome(
                            true,
                            prepared.attemptId(),
                            created.providerOrderId(),
                            prepared.connectionId(),
                            prepared.connectionRef(),
                            null,
                            null);
                }
                case CreateOrderOutcome.DefinitiveRejection rejected ->
                    failAttempt(
                            tenantId,
                            prepared,
                            PaymentOutcomeUncertainty.NONE,
                            rejected.safeCode(),
                            rejected.safeReason(),
                            dbNow);
                case CreateOrderOutcome.AmbiguousFailure ambiguous ->
                    failAttempt(
                            tenantId,
                            prepared,
                            ambiguous.uncertainty(),
                            ambiguous.safeCode(),
                            ambiguous.safeReason(),
                            dbNow);
            };
        });
    }

    private TestPaymentOutcome failAttempt(
            UUID tenantId,
            PreparedTestAttempt prepared,
            PaymentOutcomeUncertainty uncertainty,
            String rawCode,
            String rawReason,
            Instant dbNow) {
        String safeCode = SafeMetadataSanitizer.sanitizeSummary(rawCode, 64);
        String safeReason = SafeMetadataSanitizer.sanitizeSummary(rawReason, 240);
        attemptRepository.completeInitiationWithLeaseFence(
                tenantId,
                prepared.attemptId(),
                prepared.leaseOwner(),
                1L,
                PaymentAttemptState.FAILED,
                uncertainty,
                null,
                false,
                0,
                safeCode,
                safeReason,
                dbNow);
        return new TestPaymentOutcome(
                false,
                prepared.attemptId(),
                null,
                prepared.connectionId(),
                prepared.connectionRef(),
                safeCode,
                safeReason);
    }

    private static PaymentAttempt buildInitiatingAttempt(
            UUID attemptId,
            UUID tenantId,
            UUID orderId,
            PaymentConnection conn,
            String localOpKey,
            String leaseOwner,
            long amountPaise,
            String currency,
            Instant dbNow) {
        return new PaymentAttempt(
                attemptId,
                tenantId,
                orderId,
                conn.id(),
                conn.connectionRef(),
                conn.credentialVersion(),
                PaymentProvider.RAZORPAY,
                PaymentMode.TEST,
                conn.externalAccountId(),
                1,
                localOpKey,
                sha256Hex(localOpKey + "|" + amountPaise + "|" + currency),
                null,
                null,
                null,
                false,
                null,
                PaymentAttemptState.INITIATING,
                PaymentOutcomeUncertainty.NONE,
                amountPaise,
                currency,
                leaseOwner,
                1L,
                dbNow.plus(Duration.ofSeconds(60)),
                0,
                false,
                null,
                null,
                dbNow.plus(Duration.ofMinutes(15)),
                1L,
                dbNow,
                dbNow);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record PreparedTestAttempt(
            UUID attemptId,
            UUID connectionId,
            String connectionRef,
            String localOpKey,
            String leaseOwner,
            PaymentCredentialsPayload credentials) {}
}
