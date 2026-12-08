package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CartDtos.AddCartItemRequest;
import com.commerceos.checkout.application.CartService;
import com.commerceos.checkout.application.CheckoutOrderDtos.OrderPlacementExecution;
import com.commerceos.checkout.application.CheckoutOrderDtos.PlaceOrderRequest;
import com.commerceos.checkout.application.CheckoutOrderService;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CreateCheckoutQuoteRequest;
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.MerchantPaymentConnectionService;
import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.application.PaymentDtos.PaymentAttemptResponse;
import com.commerceos.payments.application.PaymentInitiationService;
import com.commerceos.payments.application.PaymentProviderPort.CreateRefundOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FetchPaymentRefundsOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.application.PaymentProviderPort.ProviderRefundSummary;
import com.commerceos.payments.application.PaymentReconciliationService;
import com.commerceos.payments.application.PaymentReconciliationService.ReconcileCycleOutcome;
import com.commerceos.payments.application.RefundCommitmentService;
import com.commerceos.payments.application.RefundCommitmentService.ReserveRefundCommitmentCommand;
import com.commerceos.payments.application.RefundExecutionService;
import com.commerceos.payments.application.WebhookProcessingService;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundExecutionStage;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.gateway.FakePaymentProviderAdapter;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Full-stack Phase 6C.5 integration suite covering cumulative refund balance safeguards under
 * PostgreSQL concurrency, durable two-phase refund execution outside transactions, crash/timeout
 * recovery without blind POST retries, lease-fenced stale workers, refund webhooks &amp; monotonic
 * state transitions, unknown external refund evidence, duplicate excess capture preservation,
 * restricted tenant continuity, and sanitized merchant financial exception visibility.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PaymentRefundExecutionAndConcurrencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6C5_4mK9x";
    private static final String MIGRATION_PW = "TestMig6C5_7qL2v";
    private static final String RUNTIME_PW = "TestApp6C5_9tR5w";
    private static final String KEY_ID = "rzp_live_Ref6C51234";
    private static final String ACCOUNT_ID = "acc_refund_6c5";

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @Container
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("commerceos.auth.mfa-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.auth.csrf-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-control-token", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.catalog.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.checkout.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.guest-token-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.master-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.fake-adapter-enabled", () -> "true");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private IsolationTestSupport.MutableIsolationClock clock;

    @Autowired
    private MerchantPaymentConnectionService connectionService;

    @Autowired
    private PaymentInitiationService initiationService;

    @Autowired
    private PaymentReconciliationService reconciliationService;

    @Autowired
    private RefundCommitmentService refundCommitmentService;

    @Autowired
    private RefundExecutionService refundExecutionService;

    @Autowired
    private WebhookProcessingService webhookProcessingService;

    @Autowired
    private PaymentTransactionJdbcRepository txRepository;

    @Autowired
    private RefundRecordJdbcRepository refundRepository;

    @Autowired
    private FakePaymentProviderAdapter fakeProvider;

    @Autowired
    private CartService cartService;

    @Autowired
    private CheckoutQuoteService quoteService;

    @Autowired
    private CheckoutOrderService checkoutOrderService;

    @Autowired
    private CustomerAddressService addressService;

    @Autowired
    private JdbcClient jdbcClient;

    private String keySecret;
    private String webhookSecret;

    @BeforeEach
    void resetState() throws Exception {
        fakeProvider.reset();
        refundExecutionService.setBeforeCreateOutcomePersistHook(null);
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        keySecret = "ref6c5-key-" + UUID.randomUUID();
        webhookSecret = "ref6c5-wh-" + UUID.randomUUID();
    }

    @Test
    void cumulativeRefundCapValidationReplayAndConcurrentBarrierProtection() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("refcap.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        StoreFixture otherStore = s.loomcraft();
        OrderFixture ord = placeOrderAndCaptureViaWebhook(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 5);
        long total = ord.grandTotalPaise();
        PaymentTransaction tx = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> txRepository
                        .findOrderFundingTransaction(store.tenantId(), ord.orderId())
                        .orElseThrow());

        // Validation guards: negative amount, wrong currency, cross-tenant association, IDEMPOTENCY_CONFLICT
        Instant now = clock.instant();
        assertValidationFailure(() -> commitInTx(store.tenantId(), ord.orderId(), tx.id(), "bad-amt", 0L, "INR", now));
        assertApiError(
                () -> commitInTx(store.tenantId(), ord.orderId(), tx.id(), "bad-cur", 100L, "USD", now),
                ApiErrorCode.CONFLICT);
        assertApiError(
                () -> commitInTx(otherStore.tenantId(), ord.orderId(), tx.id(), "x-ten", 100L, "INR", now),
                ApiErrorCode.NOT_FOUND);

        RefundRecord first = commitInTx(store.tenantId(), ord.orderId(), tx.id(), "op-partial-1", 10_000L, "INR", now)
                .refund();
        RefundRecord replay = commitInTx(store.tenantId(), ord.orderId(), tx.id(), "op-partial-1", 10_000L, "INR", now)
                .refund();
        assertThat(replay.id()).isEqualTo(first.id());
        assertApiError(
                () -> commitInTx(store.tenantId(), ord.orderId(), tx.id(), "op-partial-1", 20_000L, "INR", now),
                ApiErrorCode.IDEMPOTENCY_CONFLICT);

        // Concurrent CountDownLatch race for remaining balance: slices of half-remaining allow at most 1 more vs
        // overflow
        long remaining = total - 10_000L;
        long chunk = (remaining / 2L) + 1L;
        AtomicInteger createdCount = new AtomicInteger(0);
        AtomicInteger limitRejected = new AtomicInteger(0);
        runConcurrent(6, idx -> () -> {
            try {
                commitInTx(store.tenantId(), ord.orderId(), tx.id(), "conc-" + idx, chunk, "INR", now);
                createdCount.incrementAndGet();
            } catch (CommerceOsException ex) {
                if (ex.errorCode() == ApiErrorCode.REFUND_LIMIT_EXCEEDED) {
                    limitRejected.incrementAndGet();
                } else {
                    throw ex;
                }
            }
            return null;
        });
        assertThat(createdCount.get()).isEqualTo(1);
        assertThat(limitRejected.get()).isEqualTo(5);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            long committed = refundRepository.sumCommittedAmountForTransaction(store.tenantId(), tx.id());
            assertThat(committed).isEqualTo(10_000L + chunk).isLessThanOrEqualTo(total);
            // Definitively failed refund (outcomeUncertainty = NONE) releases balance for a valid retry
            jdbcClient
                    .sql("""
                            UPDATE public.refunds
                            SET status = 'FAILED', execution_stage = 'DEFINITIVELY_FAILED',
                                outcome_uncertainty = 'NONE', resolved_at = now()
                            WHERE tenant_id = :tid AND id = :rid
                            """)
                    .param("tid", store.tenantId())
                    .param("rid", first.id())
                    .update();
            return null;
        });
        commitInTx(store.tenantId(), ord.orderId(), tx.id(), "reclaim-after-def-fail", 10_000L, "INR", now);
        // Non-SYSTEM_CAPTURE_PROCESSOR obligations must not be auto-executed by 6C.5 worker
        reconciliationService.reconcileTenant(store.tenantId(), "worker-ignore-non-sys", 10);
        assertThat(fakeProvider.createRefundCallCount()).isZero();
    }

    @Test
    void crashedInProgressClaimLookupExhaustionAndCredentialRotationContinuity() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("refrot.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        OrderFixture ord = placeOrderAndCaptureCancelledException(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 2);
        RefundRecord req = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository
                        .findByOrderId(store.tenantId(), ord.orderId())
                        .getFirst());

        // Simulate worker crash mid-execution (IN_PROGRESS + expired lease, zero provider matches) -> backoff retries
        // exhaust safely
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.refunds
                            SET execution_stage = 'IN_PROGRESS', lease_owner = 'crashed-pod',
                                lease_generation = lease_generation + 1,
                                lease_until = clock_timestamp() - interval '10 minutes',
                                attempts = max_attempts - 1
                            WHERE tenant_id = :tid AND id = :rid
                            """)
                    .param("tid", store.tenantId())
                    .param("rid", req.id())
                    .update();
            return null;
        });
        fakeProvider.scriptNextFetchPaymentRefunds(
                pid -> new FetchPaymentRefundsOutcome.LookupFailed("RATE_LIMITED", "429 Too Many Requests"));
        reconciliationService.reconcileTenant(store.tenantId(), "w-exhaust", 10);
        assertThat(fakeProvider.createRefundCallCount()).isZero();
        RefundRecord exhausted = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository.findById(store.tenantId(), req.id()).orElseThrow());
        assertThat(exhausted.status()).isEqualTo(RefundStatus.SUBMITTED);
        assertThat(exhausted.exceptionRequired()).isTrue();
        assertThat(exhausted.executionStage()).isEqualTo(RefundExecutionStage.MANUAL_REVIEW_REQUIRED);

        // Rotate merchant key + webhook secret on connection -> previously captured order refund still executes cleanly
        OrderFixture ordRot = placeOrderAndCaptureCancelledException(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 2);
        AuthenticatedActor owner = new AuthenticatedActor(
                s.kitroomOwner().userId(),
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);
        var connView = connectionService.listConnections(owner, store.tenantId()).connections().stream()
                .filter(c -> c.mode() == PaymentMode.LIVE)
                .findFirst()
                .orElseThrow();
        String rotatedKeySecret = "rotated-key-secret-" + UUID.randomUUID();
        String rotatedWhSecret = "rotated-wh-secret-" + UUID.randomUUID();
        connectionService.configureOrRotateConnection(
                owner,
                store.tenantId(),
                new ConfigurePaymentConnectionRequest(
                        PaymentProvider.RAZORPAY,
                        PaymentMode.LIVE,
                        ACCOUNT_ID,
                        "rzp_live_Rot6C59999",
                        rotatedKeySecret,
                        rotatedWhSecret),
                connView.version());

        fakeProvider.setDefaultCreatedRefundStatus("processed");
        reconciliationService.reconcileTenant(store.tenantId(), "w-after-rotate", 10);
        RefundRecord rotDone = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository
                        .findByOrderId(store.tenantId(), ordRot.orderId())
                        .getFirst());
        assertThat(rotDone.status()).isEqualTo(RefundStatus.SUCCEEDED);
    }

    @Test
    void durableRefundExecutionHandlesLocalPersistFailureCrashRecoveryAndWorkerFencing() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("refexec.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        OrderFixture ord = placeOrderAndCaptureCancelledException(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 2);

        // 1. Concurrent workers competing for the same REQUESTED refund -> only 1 external POST
        fakeProvider.setDefaultCreatedRefundStatus("processed");
        runConcurrent(4, idx -> () -> reconciliationService.reconcileTenant(store.tenantId(), "w-race-" + idx, 10));
        assertThat(fakeProvider.createRefundCallCount()).isEqualTo(1);
        RefundRecord done = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository
                        .findByOrderId(store.tenantId(), ord.orderId())
                        .getFirst());
        assertThat(done.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(done.executionStage()).isEqualTo(RefundExecutionStage.COMPLETED);
        assertThat(done.providerRefundId()).startsWith("rfnd_fake_");

        // 2. External provider succeeds, then local TX B persist fails -> zero duplicate POST, GET recovers rfnd ID
        OrderFixture ordCrash = placeOrderAndCaptureCancelledException(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 2);
        fakeProvider.reset();
        fakeProvider.setDefaultCreatedRefundStatus("processed");
        refundExecutionService.setBeforeCreateOutcomePersistHook(() -> {
            throw new IllegalStateException("Simulated transient DB failure after provider refund created");
        });
        ReconcileCycleOutcome crashed = reconciliationService.reconcileTenant(store.tenantId(), "w-crash", 10);
        refundExecutionService.setBeforeCreateOutcomePersistHook(null);
        assertThat(fakeProvider.createRefundCallCount()).isEqualTo(1);
        assertThat(crashed.refundOutcome().executedAmbiguous()).isEqualTo(1);

        RefundRecord pendingRecovery = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository
                        .findByOrderId(store.tenantId(), ordCrash.orderId())
                        .getFirst());
        assertThat(pendingRecovery.status()).isEqualTo(RefundStatus.SUBMITTED);
        assertThat(pendingRecovery.outcomeUncertainty()).isEqualTo(RefundOutcomeUncertainty.LOCAL_PERSIST_FAILED);
        assertThat(pendingRecovery.executionStage()).isEqualTo(RefundExecutionStage.RECONCILIATION_REQUIRED);

        // Fast-forward past backoff and reconcile -> GET matches receipt, promotes to SUCCEEDED with ZERO new POST
        backdateRefundRetryAndLease(
                store.tenantId(), pendingRecovery.id(), clock.instant().minusSeconds(30));
        reconciliationService.reconcileTenant(store.tenantId(), "w-recover", 10);
        assertThat(fakeProvider.createRefundCallCount()).isEqualTo(1);
        assertThat(fakeProvider.refundLookupCallCount()).isGreaterThanOrEqualTo(1);
        RefundRecord recovered = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository
                        .findById(store.tenantId(), pendingRecovery.id())
                        .orElseThrow());
        assertThat(recovered.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(recovered.outcomeUncertainty()).isEqualTo(RefundOutcomeUncertainty.NONE);
        assertThat(recovered.providerRefundId()).startsWith("rfnd_fake_");

        // 3. Stale worker lease fence: paused worker completes after fast worker recovered -> stale update rejected
        OrderFixture ordFence = placeOrderAndCaptureCancelledException(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 2);
        fakeProvider.reset();
        CountDownLatch workerInProvider = new CountDownLatch(1);
        CountDownLatch releaseStaleWorker = new CountDownLatch(1);
        fakeProvider.scriptNextCreateRefund(cmd -> {
            workerInProvider.countDown();
            try {
                releaseStaleWorker.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return new CreateRefundOutcome.Created(new ProviderRefundSummary(
                    "rfnd_stale_01",
                    cmd.providerPaymentId(),
                    cmd.amountPaise(),
                    "INR",
                    cmd.receipt(),
                    "failed",
                    "normal",
                    "normal",
                    clock.instant().getEpochSecond(),
                    "STALE_FAIL",
                    "Stale fail"));
        });
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<ReconcileCycleOutcome> staleFuture =
                    exec.submit(() -> reconciliationService.reconcileTenant(store.tenantId(), "w-stale-a", 10));
            assertThat(workerInProvider.await(10, TimeUnit.SECONDS)).isTrue();
            RefundRecord lockedInFlight = suite.executeInTrustedTenantTx(
                    store.tenantId(),
                    () -> refundRepository
                            .findByOrderId(store.tenantId(), ordFence.orderId())
                            .getFirst());
            backdateRefundRetryAndLease(
                    store.tenantId(), lockedInFlight.id(), clock.instant().minusSeconds(120));

            fakeProvider.seedProviderRefund(new ProviderRefundSummary(
                    "rfnd_fresh_win",
                    ordFence.providerPaymentId(),
                    ordFence.grandTotalPaise(),
                    "INR",
                    lockedInFlight.providerReceipt(),
                    "processed",
                    "normal",
                    "normal",
                    clock.instant().getEpochSecond(),
                    null,
                    null));
            reconciliationService.reconcileTenant(store.tenantId(), "w-fast-b", 10);
            releaseStaleWorker.countDown();
            ReconcileCycleOutcome staleOutcome = staleFuture.get(10, TimeUnit.SECONDS);
            assertThat(staleOutcome.refundOutcome().fencedSkips()).isEqualTo(1);

            RefundRecord winner = suite.executeInTrustedTenantTx(
                    store.tenantId(),
                    () -> refundRepository
                            .findById(store.tenantId(), lockedInFlight.id())
                            .orElseThrow());
            assertThat(winner.status()).isEqualTo(RefundStatus.SUCCEEDED);
            assertThat(winner.providerRefundId()).isEqualTo("rfnd_fresh_win");
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void refundPendingWebhookReconcileRaceMonotonicityAmbiguityAndUnknownExternalRefundProtection() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("refwh.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        OrderFixture ord = placeOrderAndCaptureCancelledException(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 2);

        // 1. Timeout on POST /refund -> moves to SUBMITTED(TIMEOUT_AMBIGUOUS), NEVER re-POSTs, GET resolves pending ->
        // webhook processed
        fakeProvider.scriptNextCreateRefund(cmd -> fakeProvider.refundTimeoutAmbiguousOutcome());
        reconciliationService.reconcileTenant(store.tenantId(), "w-timeout", 10);
        assertThat(fakeProvider.createRefundCallCount()).isEqualTo(1);

        RefundRecord rec = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository
                        .findByOrderId(store.tenantId(), ord.orderId())
                        .getFirst());
        assertThat(rec.status()).isEqualTo(RefundStatus.SUBMITTED);
        assertThat(rec.outcomeUncertainty()).isEqualTo(RefundOutcomeUncertainty.TIMEOUT_AMBIGUOUS);

        fakeProvider.seedProviderRefund(new ProviderRefundSummary(
                "rfnd_pend_01",
                ord.providerPaymentId(),
                ord.grandTotalPaise(),
                "INR",
                rec.providerReceipt(),
                "pending",
                "normal",
                "normal",
                clock.instant().getEpochSecond(),
                null,
                null));
        backdateRefundRetryAndLease(store.tenantId(), rec.id(), clock.instant().minusSeconds(30));
        reconciliationService.reconcileTenant(store.tenantId(), "w-get-pend", 10);
        assertThat(fakeProvider.createRefundCallCount()).isEqualTo(1);
        RefundRecord stillPending = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository.findById(store.tenantId(), rec.id()).orElseThrow());
        assertThat(stillPending.status()).isEqualTo(RefundStatus.SUBMITTED);
        assertThat(stillPending.executionStage()).isEqualTo(RefundExecutionStage.PROVIDER_PENDING);

        // 2. Concurrent refund.processed webhook + worker reconciliation -> single SUCCEEDED, stale failed cannot
        // regress
        String processedPayload = refundWebhookJson(
                "refund.processed",
                ord.accountId(),
                "rfnd_pend_01",
                ord.providerPaymentId(),
                ord.grandTotalPaise(),
                stillPending.providerReceipt(),
                "processed");
        deliverSignedWebhook(ord.connectionRef(), "evt_ref_proc_1", processedPayload);
        deliverSignedWebhook(ord.connectionRef(), "evt_ref_proc_1", processedPayload); // duplicate idempotent
        fakeProvider.seedProviderRefund(new ProviderRefundSummary(
                "rfnd_pend_01",
                ord.providerPaymentId(),
                ord.grandTotalPaise(),
                "INR",
                rec.providerReceipt(),
                "processed",
                "normal",
                "normal",
                clock.instant().getEpochSecond(),
                null,
                null));
        backdateRefundRetryAndLease(store.tenantId(), rec.id(), clock.instant().minusSeconds(30));
        runConcurrent(2, i -> () -> reconciliationService.reconcileTenant(store.tenantId(), "w-wh-race-" + i, 10));

        RefundRecord succeeded = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository.findById(store.tenantId(), rec.id()).orElseThrow());
        assertThat(succeeded.status()).isEqualTo(RefundStatus.SUCCEEDED);

        // Stale refund.failed after SUCCEEDED flags conflict exception without regressing SUCCEEDED status!
        deliverSignedWebhook(
                ord.connectionRef(),
                "evt_ref_stale_fail",
                refundWebhookJson(
                        "refund.failed",
                        ord.accountId(),
                        "rfnd_pend_01",
                        ord.providerPaymentId(),
                        ord.grandTotalPaise(),
                        stillPending.providerReceipt(),
                        "failed"));
        reconciliationService.reconcileTenant(store.tenantId(), "w-conflict-wh", 10);
        RefundRecord afterStaleFail = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository.findById(store.tenantId(), rec.id()).orElseThrow());
        assertThat(afterStaleFail.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(afterStaleFail.exceptionRequired()).isTrue();
        assertThat(afterStaleFail.outcomeUncertainty()).isEqualTo(RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE);
    }

    @Test
    void multipleMatchingRefundsAndUnknownExternalRefundEvidenceBlockExcessLocalRefunds() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("refext.shopper@commerceos.test");
        StoreFixture store = s.kitroom();

        // 1. Multiple matching refunds + lookup exhaustion escalate cleanly without choosing blindly
        OrderFixture ordAmbig = placeOrderAndCaptureCancelledException(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 2);
        fakeProvider.scriptNextCreateRefund(cmd -> fakeProvider.refundTimeoutAmbiguousOutcome());
        reconciliationService.reconcileTenant(store.tenantId(), "w-ambig-init", 10);
        RefundRecord ambRec = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository
                        .findByOrderId(store.tenantId(), ordAmbig.orderId())
                        .getFirst());
        ProviderRefundSummary dupA = new ProviderRefundSummary(
                "rfnd_dup_a",
                ordAmbig.providerPaymentId(),
                ordAmbig.grandTotalPaise(),
                "INR",
                ambRec.providerReceipt(),
                "processed",
                "normal",
                "normal",
                clock.instant().getEpochSecond(),
                null,
                null);
        ProviderRefundSummary dupB = new ProviderRefundSummary(
                "rfnd_dup_b",
                ordAmbig.providerPaymentId(),
                ordAmbig.grandTotalPaise(),
                "INR",
                ambRec.providerReceipt(),
                "pending",
                "normal",
                "normal",
                clock.instant().getEpochSecond(),
                null,
                null);
        fakeProvider.scriptNextFetchPaymentRefunds(pid -> new FetchPaymentRefundsOutcome.Found(List.of(dupA, dupB)));
        backdateRefundRetryAndLease(
                store.tenantId(), ambRec.id(), clock.instant().minusSeconds(30));
        reconciliationService.reconcileTenant(store.tenantId(), "w-ambig-dup", 10);
        RefundRecord escalated = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> refundRepository.findById(store.tenantId(), ambRec.id()).orElseThrow());
        assertThat(escalated.exceptionRequired()).isTrue();
        assertThat(escalated.outcomeUncertainty()).isEqualTo(RefundOutcomeUncertainty.AMBIGUOUS_MULTIPLE_MATCHES);
        assertThat(escalated.executionStage()).isEqualTo(RefundExecutionStage.MANUAL_REVIEW_REQUIRED);

        // 4. Unknown external refund webhook reserves cumulative balance & blocks excessive local refund
        OrderFixture ordExt = placeOrderAndCaptureViaWebhook(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 2);
        long half = ordExt.grandTotalPaise() / 2L;
        deliverSignedWebhook(
                ordExt.connectionRef(),
                "evt_ext_ref_1",
                refundWebhookJson(
                        "refund.processed",
                        ordExt.accountId(),
                        "rfnd_external_dash_01",
                        ordExt.providerPaymentId(),
                        half,
                        null,
                        "processed"));
        // Also test unmatched unknown payment refund webhook (never linked to any wrong order)
        deliverSignedWebhook(
                ordExt.connectionRef(),
                "evt_ext_unknown_pay",
                refundWebhookJson(
                        "refund.processed",
                        ordExt.accountId(),
                        "rfnd_unknown_pay_1",
                        "pay_nonexistent_999",
                        10_000L,
                        null,
                        "processed"));
        reconciliationService.reconcileTenant(store.tenantId(), "w-ext", 10);

        PaymentTransaction extTx = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> txRepository
                        .findOrderFundingTransaction(store.tenantId(), ordExt.orderId())
                        .orElseThrow());
        assertApiError(
                () -> commitInTx(
                        store.tenantId(),
                        ordExt.orderId(),
                        extTx.id(),
                        "attempt-exceed-after-ext",
                        ordExt.grandTotalPaise(),
                        "INR",
                        clock.instant()),
                ApiErrorCode.REFUND_LIMIT_EXCEEDED);
        // Exact remaining balance succeeds!
        long remaining = ordExt.grandTotalPaise() - half;
        commitInTx(
                store.tenantId(),
                ordExt.orderId(),
                extTx.id(),
                "exact-remaining-after-ext",
                remaining,
                "INR",
                clock.instant());
    }

    @Test
    void excessCapturePreservesValidOrderRestrictedTenantContinuityAndMerchantFinancialVisibility() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("refvis.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        StoreFixture otherStore = s.loomcraft();
        OrderFixture ord = placeOrderAndCaptureViaWebhook(
                s.kitroomOwner().userId(), store, s.kitroomShopper().userId(), 2);

        // Deliver a distinct excess captured payment for the SAME order -> preserves CONFIRMED + refunds only excess
        String pay2 = "pay_excess_second_01";
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                pay2, ord.providerOrderId(), ord.grandTotalPaise(), "INR", "captured", true, null, null));
        deliverSignedWebhook(
                ord.connectionRef(),
                "evt_cap_excess_2",
                paymentCapturedJson(ord.accountId(), ord.providerOrderId(), pay2, ord.grandTotalPaise()));
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "w-excess-stage2", 10);

        // Move tenant to RESTRICTED mode + verify automatic refund still executes using historical connection!
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.tenants SET status = 'RESTRICTED' WHERE id = :tid")
                    .param("tid", store.tenantId())
                    .update();
            return null;
        });

        fakeProvider.setDefaultCreatedRefundStatus("processed");
        reconciliationService.reconcileTenant(store.tenantId(), "w-restricted-refund", 10);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            String orderStatus = jdbcClient
                    .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", ord.orderId())
                    .query(String.class)
                    .single();
            assertThat(orderStatus).isEqualTo(OrderStatus.CONFIRMED.name());
            List<PaymentTransaction> txs = txRepository.findByOrderId(store.tenantId(), ord.orderId());
            assertThat(txs).hasSize(2);
            assertThat(txs.stream()
                            .filter(t -> t.commercialStatus() == CommercialProcessingStatus.CONFIRMED_ORDER)
                            .map(PaymentTransaction::providerPaymentId))
                    .containsExactly(ord.providerPaymentId());
            assertThat(txs.stream()
                            .filter(t -> t.commercialStatus() == CommercialProcessingStatus.DUPLICATE_EXCESS_CAPTURE)
                            .map(PaymentTransaction::providerPaymentId))
                    .containsExactly(pay2);
            List<RefundRecord> refunds = refundRepository.findByOrderId(store.tenantId(), ord.orderId());
            assertThat(refunds).singleElement().satisfies(r -> {
                assertThat(r.status()).isEqualTo(RefundStatus.SUCCEEDED);
                assertThat(r.providerPaymentId()).isEqualTo(pay2);
                assertThat(r.amountPaise()).isEqualTo(ord.grandTotalPaise());
            });
            return null;
        });

        // Merchant financial exception visibility RBAC & redaction check (low-privilege member denied, owner allowed)
        suite.mockMvc()
                .perform(get("/api/v1/merchant/payments/orders/" + ord.orderId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(s.kitroomSupport().sessionCookie()))
                .andExpect(status().isForbidden());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/payments/orders/" + ord.orderId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderExceptionFlag").value(true))
                .andExpect(jsonPath("$.transactions.length()").value(2))
                .andExpect(jsonPath("$.refunds[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refunds[0].leaseOwner").doesNotExist())
                .andExpect(jsonPath("$.refunds[0].providerReceipt").doesNotExist());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/refunds")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray());

        // Cross-tenant isolation rejected cleanly
        suite.mockMvc()
                .perform(get("/api/v1/merchant/payments/orders/" + ord.orderId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", otherStore.tenantId().toString())
                        .cookie(s.loomcraftOwner().sessionCookie()))
                .andExpect(status().isNotFound());
    }

    private RefundCommitmentService.ReserveOutcome commitInTx(
            UUID tenantId, UUID orderId, UUID txId, String opKey, long amountPaise, String currency, Instant now) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> refundCommitmentService.commitRefundObligationInTx(new ReserveRefundCommitmentCommand(
                        tenantId,
                        orderId,
                        txId,
                        RefundChannel.GATEWAY,
                        opKey,
                        amountPaise,
                        currency,
                        "LATE_CAPTURE_INSUFFICIENT_STOCK",
                        "Test commitment",
                        "MERCHANT_REFUND_TEST",
                        8,
                        now)));
    }

    private OrderFixture placeOrderAndCaptureViaWebhook(
            UUID ownerUserId, StoreFixture store, UUID shopperUserId, int stockQty) throws Exception {
        String connRef = configureLiveConnection(ownerUserId, store.tenantId());
        AuthenticatedActor shopper = shopperActor(store.tenantId(), shopperUserId);
        UUID orderId = placeOrder(store.tenantId(), shopper, stockQty);
        PaymentAttemptResponse att =
                initiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "init-" + orderId);
        String payId = "pay_cap_" + orderId.toString().substring(0, 8);
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                payId, att.providerOrderId(), att.expectedAmountPaise(), "INR", "captured", true, null, null));
        deliverSignedWebhook(
                connRef,
                "evt_cap_" + orderId,
                paymentCapturedJson(ACCOUNT_ID, att.providerOrderId(), payId, att.expectedAmountPaise()));
        reconciliationService.reconcileTenant(store.tenantId(), "w-init-cap", 10);
        return new OrderFixture(orderId, connRef, ACCOUNT_ID, att.providerOrderId(), payId, att.expectedAmountPaise());
    }

    private OrderFixture placeOrderAndCaptureCancelledException(
            UUID ownerUserId, StoreFixture store, UUID shopperUserId, int stockQty) throws Exception {
        String connRef = configureLiveConnection(ownerUserId, store.tenantId());
        AuthenticatedActor shopper = shopperActor(store.tenantId(), shopperUserId);
        UUID orderId = placeOrder(store.tenantId(), shopper, stockQty);
        PaymentAttemptResponse att =
                initiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "init-" + orderId);
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.orders SET status = 'CANCELLED' WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", orderId)
                    .update();
            return null;
        });
        String payId = "pay_cancel_cap_" + orderId.toString().substring(0, 8);
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                payId, att.providerOrderId(), att.expectedAmountPaise(), "INR", "captured", true, null, null));
        deliverSignedWebhook(
                connRef,
                "evt_cancap_" + orderId,
                paymentCapturedJson(ACCOUNT_ID, att.providerOrderId(), payId, att.expectedAmountPaise()));
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "w-init-cancap", 10);
        return new OrderFixture(orderId, connRef, ACCOUNT_ID, att.providerOrderId(), payId, att.expectedAmountPaise());
    }

    private String configureLiveConnection(UUID ownerUserId, UUID tenantId) {
        AuthenticatedActor owner = new AuthenticatedActor(
                ownerUserId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);
        var existing = connectionService.listConnections(owner, tenantId).connections().stream()
                .filter(c -> c.mode() == PaymentMode.LIVE)
                .findFirst();
        if (existing.isPresent()) {
            return existing.get().connectionRef();
        }
        return connectionService
                .configureOrRotateConnection(
                        owner,
                        tenantId,
                        new ConfigurePaymentConnectionRequest(
                                PaymentProvider.RAZORPAY,
                                PaymentMode.LIVE,
                                ACCOUNT_ID,
                                KEY_ID,
                                keySecret,
                                webhookSecret),
                        null)
                .connectionRef();
    }

    private UUID placeOrder(UUID tenantId, AuthenticatedActor shopper, int stockQty) {
        UUID variantId = seedCatalogInventoryAndShipping(tenantId, stockQty);
        UUID existingAddrId = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "SELECT id FROM public.customer_addresses WHERE tenant_id = :tid AND customer_id = :cid LIMIT 1")
                        .param("tid", tenantId)
                        .param("cid", shopper.userId())
                        .query(UUID.class)
                        .optional()
                        .orElse(null));
        UUID addressId = existingAddrId != null
                ? existingAddrId
                : addressService
                        .createAddress(
                                shopper,
                                tenantId,
                                new CreateCustomerAddressRequest(
                                        "Shopper",
                                        "9876543210",
                                        "101 Road",
                                        null,
                                        "Bengaluru",
                                        "KA",
                                        "560001",
                                        "IN",
                                        true))
                        .id();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("198.51.100.44");
        var cart = cartService.addItem(
                shopper, tenantId, new AddCartItemRequest(variantId, 1, List.of()), req, new MockHttpServletResponse());
        var quote = quoteService.createQuote(
                shopper,
                tenantId,
                new CreateCheckoutQuoteRequest(cart.version(), addressId, null, PaymentMethod.PREPAID),
                req,
                new MockHttpServletResponse());
        OrderPlacementExecution placed = checkoutOrderService.placeOrder(
                shopper,
                tenantId,
                null,
                "place-" + UUID.randomUUID(),
                new PlaceOrderRequest(quote.quoteId(), "ref6c5@example.com", "9876543210"));
        return placed.response().orderId();
    }

    private UUID seedCatalogInventoryAndShipping(UUID tenantId, int stockQty) {
        UUID locId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        Instant now = clock.instant();
        OffsetDateTime odt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String prefix = "29ABCDE1234F1Z";
        String gstin = prefix + GstinValidator.computeCheckDigit(prefix);

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.tenant_settings SET gst_registration_type='REGULAR', gstin=:gstin, "
                                    + "registered_state_code='KA', tax_inclusive_pricing=false, cod_enabled=false WHERE tenant_id=:tid")
                    .param("gstin", gstin)
                    .param("tid", tenantId)
                    .update();
            boolean hasLocation = Boolean.TRUE.equals(jdbcClient
                    .sql("SELECT EXISTS (SELECT 1 FROM public.stock_locations WHERE tenant_id = :tid)")
                    .param("tid", tenantId)
                    .query(Boolean.class)
                    .single());
            UUID effectiveLocId = hasLocation
                    ? jdbcClient
                            .sql("SELECT id FROM public.stock_locations WHERE tenant_id = :tid LIMIT 1")
                            .param("tid", tenantId)
                            .query(UUID.class)
                            .single()
                    : locId;
            if (!hasLocation) {
                jdbcClient
                        .sql(
                                "INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                                        + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                                        + "VALUES (:id, :tid, 'wh-6c5', 'Main WH', '1 Main St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, :now, :now)")
                        .param("id", effectiveLocId)
                        .param("tid", tenantId)
                        .param("now", odt)
                        .update();
                jdbcClient
                        .sql(
                                "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                        + "max_unit_price_paise, gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at) "
                                        + "VALUES (:id, :tid, 'STANDARD', '61091000', 0, NULL, 1200, :from, NULL, 'ACTIVE', 1, :now, :now)")
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("from", odt.minusHours(1))
                        .param("now", odt)
                        .update();
                jdbcClient
                        .sql(
                                "INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                                        + "cod_rules, active, version, created_at, updated_at) "
                                        + "VALUES (:id, :tid, 'KA Zone', '{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', "
                                        + "'{\"flatChargePaise\":0}'::jsonb, '{\"enabled\":false}'::jsonb, true, 1, :now, :now)")
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("now", odt)
                        .update();
            }
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :title, :slug, 'PUBLISHED', :tc, '61091000', 'IN', false, :now, 1, :now, :now)")
                    .param("id", productId)
                    .param("tid", tenantId)
                    .param("title", "Item " + suffix)
                    .param("slug", "item-" + suffix)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, :sku, 'DEFAULT', 149900, NULL, 'INR', true, 200, 1, :now, :now)")
                    .param("id", variantId)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("sku", ("SKU-" + suffix).toUpperCase(Locale.ROOT))
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                                    + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :vid, :lid, :onHand, 0, 0, 0, 2, false, 1, :now, :now)")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", variantId)
                    .param("lid", effectiveLocId)
                    .param("onHand", stockQty)
                    .param("now", odt)
                    .update();
            return null;
        });
        return variantId;
    }

    private void deliverSignedWebhook(String connRef, String eventId, String payload) throws Exception {
        String sig = hmacHex(webhookSecret, payload);
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connRef)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Event-Id", eventId)
                        .header("X-Razorpay-Signature", sig)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true));
    }

    private void backdateRefundRetryAndLease(UUID tenantId, UUID refundId, Instant ignoredTargetTime) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient.sql("""
                    UPDATE public.refunds
                    SET next_retry_at = clock_timestamp() - interval '10 minutes',
                        lease_until = CASE
                            WHEN lease_owner IS NOT NULL THEN clock_timestamp() - interval '10 minutes'
                            ELSE NULL
                        END
                    WHERE tenant_id = :tid AND id = :rid
                    """).param("tid", tenantId).param("rid", refundId).update();
            return null;
        });
    }

    private static String paymentCapturedJson(String accountId, String providerOrderId, String paymentId, long amt) {
        return """
                {"entity":"event","account_id":"%s","event":"payment.captured","contains":["payment"],
                 "payload":{"payment":{"entity":{"id":"%s","entity":"payment","order_id":"%s",
                 "amount":%d,"currency":"INR","status":"captured","captured":true}}}}
                """.formatted(accountId, paymentId, providerOrderId, amt);
    }

    private static String refundWebhookJson(
            String eventType,
            String accountId,
            String refundId,
            String paymentId,
            long amountPaise,
            String receipt,
            String refundStatus) {
        String receiptField = receipt == null ? "null" : "\"" + receipt + "\"";
        return """
                {"entity":"event","account_id":"%s","event":"%s","contains":["refund","payment"],
                 "payload":{"refund":{"entity":{"id":"%s","entity":"refund","payment_id":"%s",
                 "amount":%d,"currency":"INR","receipt":%s,"status":"%s","speed_requested":"normal","speed_processed":"normal"}}}}
                """.formatted(accountId, eventType, refundId, paymentId, amountPaise, receiptField, refundStatus);
    }

    private static AuthenticatedActor shopperActor(UUID tenantId, UUID shopperUserId) {
        return new AuthenticatedActor(
                shopperUserId,
                AuthAudience.SHOPPER,
                AuthSessionState.AUTHENTICATED,
                tenantId,
                UUID.randomUUID(),
                null,
                false);
    }

    private static <T> void runConcurrent(int threads, IntTask<T> taskFactory) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return taskFactory.create(idx).call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<T> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void assertApiError(Callable<?> call, ApiErrorCode expectedCode) {
        assertThatThrownBy(call::call)
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(expectedCode);
    }

    private static void assertValidationFailure(Callable<?> call) {
        assertThatThrownBy(call::call).isInstanceOf(CommerceOsException.class);
    }

    private static String hmacHex(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    @FunctionalInterface
    private interface IntTask<T> {
        Callable<T> create(int index);
    }

    private record OrderFixture(
            UUID orderId,
            String connectionRef,
            String accountId,
            String providerOrderId,
            String providerPaymentId,
            long grandTotalPaise) {}
}
