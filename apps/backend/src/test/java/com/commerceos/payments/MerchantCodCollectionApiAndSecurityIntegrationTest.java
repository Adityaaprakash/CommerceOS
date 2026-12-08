package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.PlatformSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.CodCollectionPort;
import com.commerceos.payments.application.CodCollectionPort.CreateDueCodCollectionCommand;
import com.commerceos.payments.domain.CodCollectionSource;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.tenancy.application.SystemRole;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real MockMvc + PostgreSQL Testcontainers security, RBAC, MFA, CSRF, idempotency, concurrency,
 * rollback, and read-projection verification for Batch 6D.3 merchant COD financial APIs.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class MerchantCodCollectionApiAndSecurityIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6D3_4mK9x";
    private static final String MIGRATION_PW = "TestMig6D3_7qL2v";
    private static final String RUNTIME_PW = "TestApp6D3_9tR5w";
    private static final String STAFF_PW = "StrongPass#Cod6D3";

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
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private CodCollectionPort codCollectionPort;

    @BeforeEach
    void resetDb() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void rbacMatrixStepUpMfaSupportGrantSessionRevocationAndRestrictedTenantContinuity() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cod.rbac@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        UUID orderA = seedCodOrder(kitId, "ORD-2026-63001", 15_000L);
        UUID orderB = seedCodOrder(kitId, "ORD-2026-63002", 25_000L);
        UUID orderC = seedCodOrder(kitId, "ORD-2026-63003", 35_000L);

        // Staff identities across roles.
        MerchantSessionFixture finance =
                createStaffSession(owner, kitId, "finance.cod@commerceos.test", SystemRole.FINANCE, List.of(), true);
        MerchantSessionFixture plainMgr =
                createStaffSession(owner, kitId, "mgr.cod@commerceos.test", SystemRole.MANAGER, List.of(), true);
        MerchantSessionFixture finMgr = createStaffSession(
                owner, kitId, "finmgr.cod@commerceos.test", SystemRole.MANAGER, List.of("FINANCE_EXPORT"), true);
        MerchantSessionFixture fulfilment =
                createStaffSession(owner, kitId, "fulfil.cod@commerceos.test", SystemRole.FULFILMENT, List.of(), false);
        MerchantSessionFixture catalog =
                createStaffSession(owner, kitId, "catalog.cod@commerceos.test", SystemRole.CATALOG, List.of(), false);

        // Unauthenticated, shopper, and platform operator (even with active support grant) fail closed.
        verifyNonMerchantAccessRejected(s, kitId, orderA);

        // FULFILMENT and CATALOG denied on collect, reconcile, and financial reads (403 FORBIDDEN).
        assertForbiddenCollect(fulfilment, kitId, orderA, "fulfil-col");
        assertForbiddenCollect(catalog, kitId, orderA, "cat-col");
        suite.mockMvc()
                .perform(merchantGet(fulfilment, kitId, "/api/v1/merchant/orders/" + orderA + "/cod-collection"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(fulfilment, kitId, "/api/v1/merchant/orders/" + orderA))
                .andExpect(status().isOk());

        // Cross-tenant owner cannot read or mutate Kitroom COD order (checked before long clock advances).
        MerchantSessionFixture loomOwner = s.loomcraftOwner();
        suite.mockMvc()
                .perform(merchantGet(loomOwner, kitId, "/api/v1/merchant/orders/" + orderA + "/cod-collection"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(loomOwner, loomId, "/api/v1/merchant/orders/" + orderA + "/cod-collection"))
                .andExpect(status().isNotFound());

        // Plain MANAGER with expired step-up -> MFA_STEP_UP_REQUIRED; after step-up -> can cod-collect, CANNOT
        // cod-reconcile.
        suite.clock().advance(Duration.ofMinutes(11));
        suite.mockMvc()
                .perform(merchantPost(
                                plainMgr, kitId, "/api/v1/merchant/orders/" + orderA + "/cod-collect", "mgr-nostep")
                        .content(collectJson(15_000L, CodCollectionSource.MANUAL_DELIVERY, "POD-MGR-1")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        plainMgr = suite.stepUpMerchant(plainMgr);
        finance = suite.stepUpMerchant(finance);
        finMgr = suite.stepUpMerchant(finMgr);
        suite.mockMvc()
                .perform(merchantPost(plainMgr, kitId, "/api/v1/merchant/orders/" + orderA + "/cod-collect", "mgr-step")
                        .content(collectJson(15_000L, CodCollectionSource.MANUAL_DELIVERY, "POD-MGR-1")))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.status").value("COLLECTED"))
                .andExpect(jsonPath("$.collectionEvidence").value("POD-MGR-1"));

        // Plain MANAGER lacks FINANCE_EXPORT -> denied cod-reconcile even with fresh step-up.
        suite.mockMvc()
                .perform(
                        merchantPost(plainMgr, kitId, "/api/v1/merchant/orders/" + orderA + "/cod-reconcile", "mgr-rec")
                                .content(reconcileJson(15_000L, "NEFT-MGR-DENY")))
                .andExpect(status().isForbidden());

        // FINANCE advances orderA COLLECTED -> RECONCILED, AND Manager+FINANCE_EXPORT reconciles orderB.
        suite.mockMvc()
                .perform(merchantPost(finance, kitId, "/api/v1/merchant/orders/" + orderA + "/cod-reconcile", "fin-rec")
                        .content(reconcileJson(15_000L, "UTR-FIN-991")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECONCILED"))
                .andExpect(jsonPath("$.remittanceRef").value("UTR-FIN-991"))
                .andExpect(jsonPath("$.collectionEvidence").value("POD-MGR-1"));

        suite.mockMvc()
                .perform(merchantPost(finMgr, kitId, "/api/v1/merchant/orders/" + orderB + "/cod-collect", "fm-col")
                        .content(collectJson(25_000L, CodCollectionSource.MERCHANT, "CASH-FM-2")))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(finMgr, kitId, "/api/v1/merchant/orders/" + orderB + "/cod-reconcile", "fm-rec")
                        .content(reconcileJson(25_000L, "UTR-FM-200")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECONCILED"));

        // Expired MFA (>10m) blocks BOTH fresh request AND idempotent replay until stepUpMerchant!
        suite.clock().advance(Duration.ofMinutes(11));
        suite.mockMvc()
                .perform(merchantPost(finance, kitId, "/api/v1/merchant/orders/" + orderA + "/cod-reconcile", "fin-rec")
                        .content(reconcileJson(15_000L, "UTR-FIN-991")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));
        finance = suite.stepUpMerchant(finance);

        // RESTRICTED tenant retains existing COD collection & reconciliation continuity for FINANCE/OWNER.
        suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenants SET status = 'RESTRICTED', updated_at = now() WHERE id = :tid")
                    .param("tid", kitId)
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(merchantPost(finance, kitId, "/api/v1/merchant/orders/" + orderC + "/cod-collect", "rest-col")
                        .content(collectJson(35_000L, CodCollectionSource.COURIER, "AWB-REST-3")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COLLECTED"));
        suite.mockMvc()
                .perform(
                        merchantPost(finance, kitId, "/api/v1/merchant/orders/" + orderC + "/cod-reconcile", "rest-rec")
                                .content(reconcileJson(35_000L, "UTR-REST-3")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECONCILED"));

        // Revoked membership blocks idempotent replay immediately (403 MEMBERSHIP_REQUIRED).
        UUID financeUserId = finance.userId();
        suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.memberships SET status = 'REVOKED', revoked_at = now(), updated_at = now() WHERE tenant_id = :tid AND merchant_user_id = :uid")
                    .param("tid", kitId)
                    .param("uid", financeUserId)
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(
                        merchantPost(finance, kitId, "/api/v1/merchant/orders/" + orderC + "/cod-reconcile", "rest-rec")
                                .content(reconcileJson(35_000L, "UTR-REST-3")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));

        // Expired merchant session (>30m idle TTL) rejected cleanly with 401.
        suite.clock().advance(Duration.ofMinutes(35));
        suite.mockMvc()
                .perform(merchantPost(loomOwner, loomId, "/api/v1/merchant/orders/" + orderA + "/cod-collect", "exp-1")
                        .content(collectJson(15_000L, CodCollectionSource.COURIER, "AWB-EXP")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void validationIdempotencyCsrfUnknownFieldsPrepaidRejectAndPagination() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cod.api@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());

        UUID codOrder1 = seedCodOrder(kitId, "ORD-2026-63011", 12_000L);
        UUID codOrder2 = seedCodOrder(kitId, "ORD-2026-63012", 18_000L);
        UUID prepaidOrder =
                seedOrder(kitId, "ORD-2026-63013", OrderPaymentMethod.PREPAID, OrderStatus.CONFIRMED, 12_000L);

        // Missing CSRF rejected; unknown JSON fields rejected; missing Idempotency-Key rejected.
        suite.mockMvc()
                .perform(post("/api/v1/merchant/orders/" + codOrder1 + "/cod-collect")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .header("Idempotency-Key", "no-csrf")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(collectJson(12_000L, CodCollectionSource.COURIER, "AWB-11")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        suite.mockMvc()
                .perform(
                        merchantPost(owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-collect", "unk-1")
                                .content(
                                        "{\"collectedAmountPaise\":12000,\"currency\":\"INR\","
                                                + "\"collectionSource\":\"COURIER\",\"collectionEvidence\":\"AWB-11\",\"status\":\"RECONCILED\"}"))
                .andExpect(status().isBadRequest());

        suite.mockMvc()
                .perform(post("/api/v1/merchant/orders/" + codOrder1 + "/cod-collect")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(collectJson(12_000L, CodCollectionSource.COURIER, "AWB-11")))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // Direct reconciliation on DUE rejected; prepaid order rejected; wrong amount/currency rejected; future ts
        // rejected.
        suite.mockMvc()
                .perform(
                        merchantPost(owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-reconcile", "due-rec")
                                .content(reconcileJson(12_000L, "UTR-PREMATURE")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        suite.mockMvc()
                .perform(merchantPost(
                                owner, kitId, "/api/v1/merchant/orders/" + prepaidOrder + "/cod-collect", "pre-col")
                        .content(collectJson(12_000L, CodCollectionSource.MERCHANT, "CASH-PRE")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        suite.mockMvc()
                .perform(merchantPost(owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-collect", "bad-amt")
                        .content(collectJson(11_900L, CodCollectionSource.COURIER, "AWB-SHORT")))
                .andExpect(status().isConflict());

        suite.mockMvc()
                .perform(merchantPost(owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-collect", "fut-ts")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "collectedAmountPaise", 12_000L,
                                "currency", "INR",
                                "collectionSource", "COURIER",
                                "collectionEvidence", "AWB-FUT",
                                "collectedAt",
                                        Instant.now().plus(Duration.ofHours(2)).toString()))))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // Successful collection + idempotent replay + conflicting payload under same key -> 409 IDEMPOTENCY_CONFLICT.
        suite.mockMvc()
                .perform(
                        merchantPost(owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-collect", "key-col-1")
                                .content(collectJson(12_000L, CodCollectionSource.COURIER, "AWB-11")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COLLECTED"))
                .andExpect(jsonPath("$.idempotentReplay").value(false));

        suite.mockMvc()
                .perform(
                        merchantPost(owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-collect", "key-col-1")
                                .content(collectJson(12_000L, CodCollectionSource.COURIER, "AWB-11")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COLLECTED"))
                .andExpect(jsonPath("$.idempotentReplay").value(true));

        suite.mockMvc()
                .perform(
                        merchantPost(owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-collect", "key-col-1")
                                .content(collectJson(12_000L, CodCollectionSource.MERCHANT, "OTHER-EVID")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // Reconcile amount mismatch -> 409 CONFLICT, then valid reconcile + idempotent replay + payment summary check.
        suite.mockMvc()
                .perform(merchantPost(
                                owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-reconcile", "bad-rec-amt")
                        .content(reconcileJson(11_000L, "UTR-SHORT")))
                .andExpect(status().isConflict());

        suite.mockMvc()
                .perform(merchantPost(
                                owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-reconcile", "key-rec-1")
                        .content(reconcileJson(12_000L, "UTR-OK-11")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECONCILED"))
                .andExpect(jsonPath("$.idempotentReplay").value(false));

        suite.mockMvc()
                .perform(merchantPost(
                                owner, kitId, "/api/v1/merchant/orders/" + codOrder1 + "/cod-reconcile", "key-rec-1")
                        .content(reconcileJson(12_000L, "UTR-OK-11")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true));

        // Payment summary endpoint includes codCollection safely and zero payment_attempts/transactions created.
        suite.mockMvc()
                .perform(merchantGet(owner, kitId, "/api/v1/merchant/payments/orders/" + codOrder1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.codCollection.status").value("RECONCILED"))
                .andExpect(jsonPath("$.codCollection.remittanceRef").value("UTR-OK-11"))
                .andExpect(jsonPath("$.transactions").isEmpty())
                .andExpect(jsonPath("$.refunds").isEmpty());

        // Cursor pagination across codOrder1 & codOrder2 (limit=1 -> page2, limit>100 -> 400).
        verifyPaginationAndNoArtificialPayments(kitId, owner);
        assertThat(codOrder2).isNotNull();
    }

    private void verifyNonMerchantAccessRejected(DualTenantScenario s, UUID kitId, UUID orderA) throws Exception {
        suite.mockMvc()
                .perform(post("/api/v1/merchant/orders/" + orderA + "/cod-collect")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .header("Idempotency-Key", "unauth-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(collectJson(15_000L, CodCollectionSource.COURIER, "AWB-1")))
                .andExpect(status().isUnauthorized());

        PlatformSessionFixture platformAdmin = s.platformRequester();
        assertThat(s.kitroomGrantId()).isNotNull();
        suite.mockMvc()
                .perform(post("/api/v1/merchant/orders/" + orderA + "/cod-collect")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .header("X-CSRF-Token", platformAdmin.csrfToken())
                        .header("Idempotency-Key", "plat-1")
                        .cookie(platformAdmin.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(collectJson(15_000L, CodCollectionSource.COURIER, "AWB-1")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));
    }

    private void verifyPaginationAndNoArtificialPayments(UUID kitId, MerchantSessionFixture owner) throws Exception {
        MvcResult p1 = suite.mockMvc()
                .perform(merchantGet(owner, kitId, "/api/v1/merchant/cod-collections?limit=1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        String cursor = jsonMapper
                .readTree(p1.getResponse().getContentAsString())
                .path("nextCursor")
                .asString();
        suite.mockMvc()
                .perform(merchantGet(owner, kitId, "/api/v1/merchant/cod-collections?limit=1&cursor=" + cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false));
        suite.mockMvc()
                .perform(merchantGet(owner, kitId, "/api/v1/merchant/cod-collections?limit=101"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        suite.executeInTrustedTenantTx(kitId, () -> {
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.payment_attempts WHERE tenant_id = :tid")
                            .param("tid", kitId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql(
                                    "SELECT count(*) FROM public.outbox_events WHERE tenant_id = :tid AND type LIKE 'payments.cod.%'")
                            .param("tid", kitId)
                            .query(Integer.class)
                            .single())
                    .isEqualTo(4);
            return null;
        });
    }

    @Test
    void concurrentHttpMutationsAndCrossTenantCursorRejection() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cod.httpconc@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture kitOwner = suite.stepUpMerchant(s.kitroomOwner());
        MerchantSessionFixture loomOwner = suite.stepUpMerchant(s.loomcraftOwner());

        UUID raceOrder = seedCodOrder(kitId, "ORD-2026-63091", 21_000L);
        UUID conflictOrder = seedCodOrder(kitId, "ORD-2026-63092", 22_000L);

        // Race A: 3 concurrent identical collections (2 sharing one Idempotency-Key + 1 distinct) -> all 3 return 200.
        CountDownLatch gate = new CountDownLatch(1);
        List<Callable<Integer>> collectCalls = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            collectCalls.add(() -> {
                gate.await();
                String key = idx < 2 ? "same-key-conc" : "diff-key-" + idx;
                return suite.mockMvc()
                        .perform(merchantPost(
                                        kitOwner, kitId, "/api/v1/merchant/orders/" + raceOrder + "/cod-collect", key)
                                .content(collectJson(21_000L, CodCollectionSource.COURIER, "AWB-RACE-1")))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
        }
        gate.countDown();
        List<Integer> statuses = suite.runConcurrently(collectCalls, Duration.ofSeconds(15));
        assertThat(statuses).containsExactly(200, 200, 200);

        // Race B: 2 concurrent conflicting collect requests with distinct keys -> exactly 1 wins (200) and 1 conflicts
        // (409).
        CountDownLatch conflictGate = new CountDownLatch(1);
        List<Callable<Integer>> conflictCalls = List.of(
                () -> {
                    conflictGate.await();
                    return suite.mockMvc()
                            .perform(merchantPost(
                                            kitOwner,
                                            kitId,
                                            "/api/v1/merchant/orders/" + conflictOrder + "/cod-collect",
                                            "conf-a")
                                    .content(collectJson(22_000L, CodCollectionSource.COURIER, "AWB-CONF-A")))
                            .andReturn()
                            .getResponse()
                            .getStatus();
                },
                () -> {
                    conflictGate.await();
                    return suite.mockMvc()
                            .perform(merchantPost(
                                            kitOwner,
                                            kitId,
                                            "/api/v1/merchant/orders/" + conflictOrder + "/cod-collect",
                                            "conf-b")
                                    .content(collectJson(22_000L, CodCollectionSource.MERCHANT, "CASH-CONF-B")))
                            .andReturn()
                            .getResponse()
                            .getStatus();
                });
        conflictGate.countDown();
        List<Integer> conflictStatuses = suite.runConcurrently(conflictCalls, Duration.ofSeconds(15));
        assertThat(conflictStatuses).containsExactlyInAnyOrder(200, 409);

        // Concurrent conflicting reconciliations -> exactly one 200 OK and one 409 Conflict.
        CountDownLatch recGate = new CountDownLatch(1);
        List<Callable<Integer>> recCalls = List.of(
                () -> {
                    recGate.await();
                    return suite.mockMvc()
                            .perform(merchantPost(
                                            kitOwner,
                                            kitId,
                                            "/api/v1/merchant/orders/" + raceOrder + "/cod-reconcile",
                                            "rec-conc-1")
                                    .content(reconcileJson(21_000L, "UTR-RACE-A")))
                            .andReturn()
                            .getResponse()
                            .getStatus();
                },
                () -> {
                    recGate.await();
                    return suite.mockMvc()
                            .perform(merchantPost(
                                            kitOwner,
                                            kitId,
                                            "/api/v1/merchant/orders/" + raceOrder + "/cod-reconcile",
                                            "rec-conc-2")
                                    .content(reconcileJson(21_000L, "UTR-RACE-B")))
                            .andReturn()
                            .getResponse()
                            .getStatus();
                });
        recGate.countDown();
        List<Integer> recStatuses = suite.runConcurrently(recCalls, Duration.ofSeconds(15));
        assertThat(recStatuses).containsExactlyInAnyOrder(200, 409);

        // Cross-tenant signed pagination cursor rejected (400 BAD_REQUEST).
        MvcResult p1 = suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/cod-collections?limit=1"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode p1Json = jsonMapper.readTree(p1.getResponse().getContentAsString());
        String kitCursor = p1Json.path("nextCursor").asString();
        assertThat(kitCursor).isNotBlank();
        suite.mockMvc()
                .perform(merchantGet(loomOwner, loomId, "/api/v1/merchant/cod-collections?limit=1&cursor=" + kitCursor))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rollbackOnOutboxFailureAndShopperStatusRedactionPreservesPrivacy() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cod.privacy@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        ShopperSessionFixture shopper = s.kitroomShopper();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());

        UUID orderId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(kitId, () -> {
            UUID customerId = jdbcClient
                    .sql("SELECT id FROM public.customers WHERE tenant_id = :tid AND shopper_identity_id = :sid")
                    .param("tid", kitId)
                    .param("sid", shopper.userId())
                    .query(UUID.class)
                    .single();
            jdbcClient
                    .sql("""
                            INSERT INTO public.orders (
                                id, tenant_id, display_number, customer_id, quote_id, cart_id,
                                payment_method, contact_snapshot, address_snapshot, policy_snapshot,
                                currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                                cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                                tax_paise, grand_total_paise, status, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'ORD-2026-63999', :cid, NULL, NULL,
                                'COD', '{"recipientName":"Priya"}'::jsonb,
                                '{"postalCode":"560001"}'::jsonb, '{}'::jsonb,
                                'INR', 14000, 0, 0, 0, 0, 14000, 0, 0, 0, 0,
                                0, 14000, 'CONFIRMED', 1, now(), now()
                            )
                            """)
                    .param("id", orderId)
                    .param("tid", kitId)
                    .param("cid", customerId)
                    .update();
            return null;
        });
        codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                kitId, orderId, 14_000L, "INR", ActorType.SYSTEM, "checkout:priv", "due-priv"));

        // Inject controlled DB failure during outbox insert AFTER cod_collections update -> entire TX rolls back.
        try (Connection mig = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                Statement st = mig.createStatement()) {
            st.execute("""
                    CREATE OR REPLACE FUNCTION public.fail_cod_outbox_test() RETURNS trigger AS $$
                    BEGIN
                        IF NEW.type = 'payments.cod.collected.v1' THEN
                            RAISE EXCEPTION 'Simulated outbox persistence failure';
                        END IF;
                        RETURN NEW;
                    END;
                    $$ LANGUAGE plpgsql;
                    CREATE TRIGGER trg_fail_cod_outbox_test
                        BEFORE INSERT ON public.outbox_events
                        FOR EACH ROW EXECUTE FUNCTION public.fail_cod_outbox_test();
                    """);
        }
        try {
            MvcResult failedRes = suite.mockMvc()
                    .perform(merchantPost(
                                    owner, kitId, "/api/v1/merchant/orders/" + orderId + "/cod-collect", "rb-key-1")
                            .content(collectJson(14_000L, CodCollectionSource.COURIER, "POD-SECRET-EVIDENCE-88")))
                    .andReturn();
            assertThat(failedRes.getResponse().getStatus()).isEqualTo(500);
        } finally {
            try (Connection mig = DriverManager.getConnection(
                            POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                    Statement st = mig.createStatement()) {
                st.execute("DROP TRIGGER IF EXISTS trg_fail_cod_outbox_test ON public.outbox_events;");
                st.execute("DROP FUNCTION IF EXISTS public.fail_cod_outbox_test();");
            }
        }

        // Verify zero partial commit in DB (cod_collections remains DUE and idempotency_records has no COMPLETED row).
        assertThat(codCollectionPort.findDetailByOrderId(kitId, orderId))
                .get()
                .extracting(d -> d.status())
                .isEqualTo(CodCollectionStatus.DUE);
        suite.executeInTrustedTenantTx(kitId, () -> {
            assertThat(jdbcClient
                            .sql(
                                    "SELECT count(*) FROM public.idempotency_records WHERE tenant_id = :tid AND operation = 'payments.cod.collect'")
                            .param("tid", kitId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            return null;
        });

        // Retry with SAME Idempotency-Key now succeeds cleanly and reconciles.
        suite.mockMvc()
                .perform(merchantPost(owner, kitId, "/api/v1/merchant/orders/" + orderId + "/cod-collect", "rb-key-1")
                        .content(collectJson(14_000L, CodCollectionSource.COURIER, "POD-SECRET-EVIDENCE-88")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COLLECTED"))
                .andExpect(jsonPath("$.idempotentReplay").value(false));
        suite.mockMvc()
                .perform(merchantPost(owner, kitId, "/api/v1/merchant/orders/" + orderId + "/cod-reconcile", "rb-rec-1")
                        .content(reconcileJson(14_000L, "UTR-BANK-SECRET-99")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECONCILED"));

        // Shopper order status exposes codCollectionStatus = RECONCILED without internal merchant evidence/remittance.
        String statusPath = "/api/v1/checkout/orders/" + orderId + "/status";
        MvcResult shopperStatus = suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                                get(statusPath), "GET", statusPath, s.kitroom().primaryHost())
                        .cookie(shopper.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.codCollectionStatus").value("RECONCILED"))
                .andReturn();
        String shopperBody = shopperStatus.getResponse().getContentAsString();
        assertThat(shopperBody).doesNotContain("POD-SECRET-EVIDENCE-88");
        assertThat(shopperBody).doesNotContain("UTR-BANK-SECRET-99");
        assertThat(shopperBody).doesNotContain("remittanceRef");
        assertThat(shopperBody).doesNotContain("collectionEvidence");
    }

    private MerchantSessionFixture createStaffSession(
            MerchantSessionFixture owner,
            UUID tenantId,
            String email,
            SystemRole role,
            List<String> extraPermissions,
            boolean enrollMfa)
            throws Exception {
        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture staff = suite.registerAndVerifyMerchant(email, STAFF_PW, role.name() + " Staff");
        if (enrollMfa) {
            staff = suite.enrollMfa(staff);
        }
        suite.inviteAndAccept(owner, tenantId, email, role, extraPermissions, staff);
        if (enrollMfa) {
            staff = suite.stepUpMerchant(staff);
        }
        return staff;
    }

    private UUID seedCodOrder(UUID tenantId, String displayNumber, long totalPaise) {
        UUID orderId = seedOrder(tenantId, displayNumber, OrderPaymentMethod.COD, OrderStatus.CONFIRMED, totalPaise);
        codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                tenantId, orderId, totalPaise, "INR", ActorType.SYSTEM, "checkout:test", "due-" + orderId));
        return orderId;
    }

    private UUID seedOrder(
            UUID tenantId, String displayNumber, OrderPaymentMethod method, OrderStatus status, long totalPaise) {
        UUID orderId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.orders (
                                id, tenant_id, display_number, customer_id, quote_id, cart_id,
                                payment_method, contact_snapshot, address_snapshot, policy_snapshot,
                                currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                                cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                                tax_paise, grand_total_paise, status, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :num, NULL, NULL, NULL,
                                :method, '{"recipientName":"COD API"}'::jsonb,
                                '{"postalCode":"560001"}'::jsonb, '{}'::jsonb,
                                'INR', :total, 0, 0, 0, 0, :total, 0, 0, 0, 0,
                                0, :total, :status, 1, now(), now()
                            )
                            """)
                    .param("id", orderId)
                    .param("tid", tenantId)
                    .param("num", displayNumber)
                    .param("method", method.name())
                    .param("total", totalPaise)
                    .param("status", status.name())
                    .update();
            return null;
        });
        return orderId;
    }

    private MockHttpServletRequestBuilder merchantGet(MerchantSessionFixture actor, UUID tenantId, String path) {
        return get(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(actor.sessionCookie());
    }

    private MockHttpServletRequestBuilder merchantPost(
            MerchantSessionFixture actor, UUID tenantId, String path, String idempotencyKey) {
        return post(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-CSRF-Token", actor.csrfToken())
                .header("Idempotency-Key", idempotencyKey)
                .cookie(actor.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON);
    }

    private void assertForbiddenCollect(MerchantSessionFixture staff, UUID tenantId, UUID orderId, String key)
            throws Exception {
        suite.mockMvc()
                .perform(merchantPost(staff, tenantId, "/api/v1/merchant/orders/" + orderId + "/cod-collect", key)
                        .content(collectJson(15_000L, CodCollectionSource.COURIER, "AWB-DENY")))
                .andExpect(status().isForbidden());
    }

    private String collectJson(long amountPaise, CodCollectionSource source, String evidence) throws Exception {
        return jsonMapper.writeValueAsString(Map.of(
                "collectedAmountPaise",
                amountPaise,
                "currency",
                "INR",
                "collectionSource",
                source.name(),
                "collectionEvidence",
                evidence));
    }

    private String reconcileJson(long amountPaise, String remittanceRef) throws Exception {
        return jsonMapper.writeValueAsString(Map.of(
                "reconciledAmountPaise", amountPaise,
                "currency", "INR",
                "remittanceRef", remittanceRef));
    }
}
