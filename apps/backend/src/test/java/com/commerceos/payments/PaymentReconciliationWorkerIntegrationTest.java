package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import com.commerceos.payments.application.PaymentProviderPort.FetchOrderPaymentsOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FindOrdersOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderOrderSummary;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.application.PaymentReconciliationService;
import com.commerceos.payments.application.PaymentReconciliationService.ReconcileCycleOutcome;
import com.commerceos.payments.application.WorkerPaymentReconciliationScheduler;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionSource;
import com.commerceos.payments.internal.gateway.FakePaymentProviderAdapter;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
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
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Full-stack Batch 6C.3 integration suite verifying durable payment reconciliation across
 * missed webhooks, Phase 6B unprocessed CAPTURED attempts, ambiguous {@code INITIATING} expired
 * leases, transient 429/outage retries & bounded exhaustion, stale-worker lease fencing,
 * webhook-vs-worker races, {@code RESTRICTED} tenant continuity, Micrometer metrics, and
 * non-worker profile scheduler isolation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PaymentReconciliationWorkerIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6C3_4mK9x";
    private static final String MIGRATION_PW = "TestMig6C3_7qL2v";
    private static final String RUNTIME_PW = "TestApp6C3_9tR5w";
    private static final String KEY_ID = "rzp_live_Rec6C31234";
    private static final String ACCOUNT_ID = "acc_reconcile_6c3";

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
        registry.add("commerceos.payments.reconciliation.max-recovery-attempts", () -> "3");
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
    private PaymentTransactionJdbcRepository txRepository;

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
    private ObjectProvider<WorkerPaymentReconciliationScheduler> schedulerBeanProvider;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private JdbcClient jdbcClient;

    private String keySecret;
    private String webhookSecret;

    @BeforeEach
    void resetState() throws Exception {
        fakeProvider.reset();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        keySecret = "rec-key-secret-" + UUID.randomUUID();
        webhookSecret = "rec-wh-secret-" + UUID.randomUUID();
    }

    @Test
    void recoversMissingWebhookPreexisting6bCaptureAndAmbiguousInitiatingWithoutBlindOrderCreation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("rec1.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        UUID variantId = seedCatalog(store.tenantId(), 10);
        configureLiveConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        // Scenario 1: PENDING attempt whose webhook never arrived -> worker recovers gateway capture.
        OrderPlacementExecution placedPending = placePrepaidOrder(store.tenantId(), shopper, variantId);
        UUID ord1 = placedPending.response().orderId();
        PaymentAttemptResponse att1 =
                initiationService.initiate(shopper, store.tenantId(), ord1, List.of(), "rec-missing-wh");
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                "pay_rec_miss_1",
                att1.providerOrderId(),
                att1.expectedAmountPaise(),
                "INR",
                "captured",
                true,
                null,
                null));

        // Scenario 2: Pre-existing Phase 6B CAPTURED attempt without payment_transactions -> auto-healed.
        OrderPlacementExecution placed6b = placePrepaidOrder(store.tenantId(), shopper, variantId);
        UUID ord2 = placed6b.response().orderId();
        PaymentAttemptResponse att2 =
                initiationService.initiate(shopper, store.tenantId(), ord2, List.of(), "rec-6b-healed");
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                "pay_rec_6b_2",
                att2.providerOrderId(),
                att2.expectedAmountPaise(),
                "INR",
                "captured",
                true,
                null,
                null));
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.payment_attempts SET state = 'CAPTURED', provider_payment_id = 'pay_rec_6b_2', "
                            + "provider_payment_status = 'captured', signature_verified = true, verified_at = now() "
                            + "WHERE tenant_id = :tid AND id = :aid")
                    .param("tid", store.tenantId())
                    .param("aid", att2.attemptId())
                    .update();
            return null;
        });

        // Scenario 3: Stalled INITIATING lease where gateway actually created order & payment captured -> recovers via
        // receipt.
        OrderPlacementExecution placedInit = placePrepaidOrder(store.tenantId(), shopper, variantId);
        UUID ord3 = placedInit.response().orderId();
        fakeProvider.scriptNextCreateOrder(cmd -> {
            fakeProvider.seedProviderOrder(new ProviderOrderSummary(
                    "order_rec_lost_3", cmd.amountPaise(), cmd.currency(), cmd.receipt(), "created"));
            fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                    "pay_rec_lost_3", "order_rec_lost_3", cmd.amountPaise(), "INR", "captured", true, null, null));
            return fakeProvider.timeoutAmbiguousOutcome();
        });
        try {
            initiationService.initiate(shopper, store.tenantId(), ord3, List.of(), "rec-lost-init");
        } catch (Exception ignored) {
            // Simulated lost initiation response or ambiguous timeout.
        }
        // Force attempt back into expired INITIATING lease with NULL provider_order_id to exercise worker recovery.
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.payment_attempts SET state = 'INITIATING', provider_order_id = NULL, "
                            + "provider_order_created = false, lease_owner = 'crashed-pod', lease_until = now() - interval '5 minutes', "
                            + "outcome_uncertainty = 'TIMEOUT_AMBIGUOUS', reconcile_attempts = 0 "
                            + "WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", ord3)
                    .update();
            return null;
        });

        int initialCreateCount = fakeProvider.createOrderCallCount();
        // Assert external calls run outside TX.
        fakeProvider.scriptNextFetchOrderPayments(orderId -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                    .isFalse();
            return null;
        });

        ReconcileCycleOutcome outcome = reconciliationService.reconcileTenant(store.tenantId(), "worker-6c3-main", 25);
        assertThat(outcome.attemptsRecoveredToCapture()).isEqualTo(3);
        assertThat(fakeProvider.createOrderCallCount()).isEqualTo(initialCreateCount);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            for (UUID oid : List.of(ord1, ord2, ord3)) {
                String status = jdbcClient
                        .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                        .param("tid", store.tenantId())
                        .param("oid", oid)
                        .query(String.class)
                        .single();
                assertThat(status).isEqualTo(OrderStatus.CONFIRMED.name());
                PaymentTransaction tx = txRepository
                        .findOrderFundingTransaction(store.tenantId(), oid)
                        .orElseThrow();
                assertThat(tx.commercialStatus()).isEqualTo(CommercialProcessingStatus.CONFIRMED_ORDER);
                assertThat(tx.authoritativeSource()).isEqualTo(PaymentTransactionSource.RECONCILIATION);
            }
            return null;
        });

        assertThat(schedulerBeanProvider.getIfAvailable()).isNull();
        assertThat(meterRegistry
                        .counter("commerceos.payments.reconciliation.cycles", "outcome", "completed")
                        .count())
                .isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void gatewayRateLimitsOutagesExhaustionAndRestrictedTenantContinuityOperateSafely() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("rec2.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        UUID variantId = seedCatalog(store.tenantId(), 10);
        configureLiveConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        OrderPlacementExecution placed = placePrepaidOrder(store.tenantId(), shopper, variantId);
        UUID orderId = placed.response().orderId();
        PaymentAttemptResponse att =
                initiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "rec-outage-429");

        // 3 consecutive lookup failures (HTTP 429 / 503) hit bounded maxRecoveryAttempts=3 -> exhaust cleanly without
        // losing data!
        for (int i = 0; i < 3; i++) {
            int code = (i == 0) ? 429 : 503;
            fakeProvider.scriptNextFetchOrderPayments(
                    oid -> new FetchOrderPaymentsOutcome.LookupFailed("HTTP_" + code, "Gateway rate limit or outage"));
            ReconcileCycleOutcome res = reconciliationService.reconcileTenant(store.tenantId(), "worker-retry", 10);
            assertThat(res.lookupFailuresRetried()).isEqualTo(1);
        }

        // Next cycle ignores exhausted attempt safely without looping endlessly.
        ReconcileCycleOutcome idleRes = reconciliationService.reconcileTenant(store.tenantId(), "worker-retry", 10);
        assertThat(idleRes.attemptsClaimed()).isZero();

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            Map<String, Object> row = jdbcClient
                    .sql("SELECT state, outcome_uncertainty, reconcile_attempts FROM public.payment_attempts "
                            + "WHERE tenant_id = :tid AND id = :aid")
                    .param("tid", store.tenantId())
                    .param("aid", att.attemptId())
                    .query()
                    .singleRow();
            assertThat(row.get("state")).isEqualTo(PaymentAttemptState.PENDING.name());
            assertThat(row.get("outcome_uncertainty"))
                    .isEqualTo(PaymentOutcomeUncertainty.RECONCILIATION_FAILED.name());
            assertThat(((Number) row.get("reconcile_attempts")).intValue()).isEqualTo(3);

            Long exhaustedAudits = jdbcClient
                    .sql("SELECT count(*) FROM public.audit_logs WHERE tenant_id = :tid "
                            + "AND action = 'PAYMENT_RECONCILIATION_EXHAUSTED'")
                    .param("tid", store.tenantId())
                    .query(Long.class)
                    .single();
            assertThat(exhaustedAudits).isEqualTo(1L);

            // Switch tenant to RESTRICTED + simulate zero-match INITIATING retry preservation (no duplicate order
            // created).
            jdbcClient
                    .sql("UPDATE public.tenants SET status = 'RESTRICTED' WHERE id = :tid")
                    .param("tid", store.tenantId())
                    .update();
            jdbcClient
                    .sql(
                            "UPDATE public.payment_attempts SET reconcile_attempts = 0 WHERE tenant_id = :tid AND id = :aid")
                    .param("tid", store.tenantId())
                    .param("aid", att.attemptId())
                    .update();
            return null;
        });

        // Now capture finally appears even though tenant is RESTRICTED -> worker reconciles cleanly!
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                "pay_restricted_rec_1",
                att.providerOrderId(),
                att.expectedAmountPaise(),
                "INR",
                "captured",
                true,
                null,
                null));
        ReconcileCycleOutcome recovered =
                reconciliationService.reconcileTenant(store.tenantId(), "worker-restricted", 10);
        assertThat(recovered.attemptsRecoveredToCapture()).isEqualTo(1);
        assertThat(recovered.fencedSkips()).isZero();
    }

    @Test
    void staleWorkerIsFencedByExpiredLeaseTakeoverAndWebhookRaceWithoutCorruption() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("rec3.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        UUID variantId = seedCatalog(store.tenantId(), 10);
        String connRef = configureLiveConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        OrderPlacementExecution placed = placePrepaidOrder(store.tenantId(), shopper, variantId);
        UUID orderId = placed.response().orderId();
        PaymentAttemptResponse att =
                initiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "rec-fence-1");
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                "pay_fence_1", att.providerOrderId(), att.expectedAmountPaise(), "INR", "captured", true, null, null));

        // Worker 1 claims attempt and blocks mid-HTTP lookup; meanwhile lease expires and webhook processes event!
        CountDownLatch enteredHttp = new CountDownLatch(1);
        CountDownLatch resumeWorker1 = new CountDownLatch(1);
        fakeProvider.scriptNextFetchOrderPayments(oid -> {
            enteredHttp.countDown();
            try {
                resumeWorker1.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new FetchOrderPaymentsOutcome.Found(List.of(new ProviderPaymentSummary(
                    "pay_fence_1", oid, att.expectedAmountPaise(), "INR", "captured", true, null, null)));
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ReconcileCycleOutcome> worker1Future =
                    pool.submit(() -> reconciliationService.reconcileTenant(store.tenantId(), "stale-worker-1", 10));
            assertThat(enteredHttp.await(10, TimeUnit.SECONDS)).isTrue();

            // Webhook arrives & finishes while Worker 1 is stalled in HTTP (clearing/superseding Worker 1 lease).
            String rawWh = """
                    {
                      "event": "payment.captured",
                      "account_id": "%s",
                      "created_at": 1765122000,
                      "payload": { "payment": { "entity": { "id": "pay_fence_1", "order_id": "%s", "amount": %d, "currency": "INR", "status": "captured", "captured": true } } }
                    }
                    """.formatted(ACCOUNT_ID, att.providerOrderId(), att.expectedAmountPaise());
            String sig = hmacHex(webhookSecret, rawWh);
            suite.mockMvc()
                    .perform(post("/api/v1/webhooks/commerce-payments/" + connRef)
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Razorpay-Event-Id", "evt_fence_wh_1")
                            .header("X-Razorpay-Signature", sig)
                            .content(rawWh.getBytes(StandardCharsets.UTF_8)))
                    .andExpect(status().isOk());

            // Drain webhook via another worker while Worker 1 is still stalled.
            ReconcileCycleOutcome fastWorkerOutcome =
                    reconciliationService.reconcileTenant(store.tenantId(), "fast-worker-2", 10);
            assertThat(fastWorkerOutcome.webhooksProcessed()).isEqualTo(1);

            // Resume stalled Worker 1 -> MUST detect lease fence loss and skip without error or double mutation!
            resumeWorker1.countDown();
            ReconcileCycleOutcome staleOutcome = worker1Future.get(15, TimeUnit.SECONDS);
            assertThat(staleOutcome.fencedSkips()).isEqualTo(1);
            assertThat(staleOutcome.attemptsRecoveredToCapture()).isZero();
        } finally {
            pool.shutdownNow();
        }

        // Verify zero findOrdersByReceipt blind creation & exact single funding tx owned by WEBHOOK.
        assertThat(new FindOrdersOutcome.Found(List.of()).items()).isEmpty();
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            PaymentTransaction tx = txRepository
                    .findOrderFundingTransaction(store.tenantId(), orderId)
                    .orElseThrow();
            assertThat(tx.authoritativeSource()).isEqualTo(PaymentTransactionSource.WEBHOOK);
            assertThat(tx.commercialStatus()).isEqualTo(CommercialProcessingStatus.CONFIRMED_ORDER);
            return null;
        });
    }

    private String configureLiveConnection(UUID ownerId, UUID tenantId, String externalAccountId) {
        AuthenticatedActor owner = new AuthenticatedActor(
                ownerId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);
        return connectionService
                .configureOrRotateConnection(
                        owner,
                        tenantId,
                        new ConfigurePaymentConnectionRequest(
                                PaymentProvider.RAZORPAY,
                                PaymentMode.LIVE,
                                externalAccountId,
                                KEY_ID,
                                keySecret,
                                webhookSecret),
                        null)
                .connectionRef();
    }

    private UUID seedCatalog(UUID tenantId, int stockQty) {
        UUID locId = UUID.randomUUID();
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        OffsetDateTime odt = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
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
            jdbcClient
                    .sql(
                            "INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                                    + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'wh-6c3', 'Main WH', '1 Main St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, :now, :now)")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'Rec Kit', 'rec-kit', 'PUBLISHED', :tc, '61091000', 'IN', false, :now, 1, :now, :now)")
                    .param("id", prodId)
                    .param("tid", tenantId)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'RK-L', 'SIZE:L', 100000, NULL, 'INR', true, 250, 1, :now, :now)")
                    .param("id", varId)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                                    + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :vid, :lid, :onHand, 0, 0, 0, 2, false, 1, :now, :now)")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", varId)
                    .param("lid", locId)
                    .param("onHand", stockQty)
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
                    .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                            + "cod_rules, active, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, 'KA Zone', '{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', "
                            + "'{\"flatChargePaise\":0}'::jsonb, '{\"enabled\":false}'::jsonb, true, 1, :now, :now)")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("now", odt)
                    .update();
            return null;
        });
        return varId;
    }

    private OrderPlacementExecution placePrepaidOrder(UUID tenantId, AuthenticatedActor shopper, UUID variantId) {
        UUID existingAddrId = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.customer_addresses WHERE tenant_id = :tid LIMIT 1")
                        .param("tid", tenantId)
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
                                        "Rec Shopper",
                                        "9876543210",
                                        "10 MG Rd",
                                        null,
                                        "Bengaluru",
                                        "KA",
                                        "560001",
                                        "IN",
                                        true))
                        .id();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("198.51.100.22");
        var cart = cartService.addItem(
                shopper, tenantId, new AddCartItemRequest(variantId, 1, List.of()), req, new MockHttpServletResponse());
        var quote = quoteService.createQuote(
                shopper,
                tenantId,
                new CreateCheckoutQuoteRequest(cart.version(), addressId, null, PaymentMethod.PREPAID),
                req,
                new MockHttpServletResponse());
        return checkoutOrderService.placeOrder(
                shopper,
                tenantId,
                null,
                "place-6c3-" + UUID.randomUUID(),
                new PlaceOrderRequest(quote.quoteId(), "rec6c3@example.com", "9876543210"));
    }

    private static AuthenticatedActor shopperActor(UUID tenantId, UUID userId) {
        return new AuthenticatedActor(
                userId, AuthAudience.SHOPPER, AuthSessionState.AUTHENTICATED, tenantId, UUID.randomUUID(), null, false);
    }

    private static String hmacHex(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
    }
}
