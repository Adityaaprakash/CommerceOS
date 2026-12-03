package com.commerceos.customers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.customers.application.CustomerDtos.CustomerAddressResponse;
import com.commerceos.customers.application.CustomerDtos.CustomerProfileResponse;
import com.commerceos.customers.application.CustomerDtos.PrivacyRequestResponse;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.CustomerDtos.SubmitPrivacyRequest;
import com.commerceos.customers.application.CustomerDtos.UpdateCustomerAddressRequest;
import com.commerceos.customers.application.CustomerDtos.UpdateCustomerProfileRequest;
import com.commerceos.customers.application.CustomerInitializationService;
import com.commerceos.customers.application.CustomerProfileService;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.CustomerRecord;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.customers.domain.PrivacyRequestType;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * High-contention concurrency & deadlock-freedom verification for Phase 4D customer profile
 * initialization/updates, single-default delivery address invariants, privacy deduplication, and
 * anonymization vs mutation races.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CustomerConcurrencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5xK4wN2k";
    private static final String MIGRATION_PW = "TestMigPw_9mH7qV1x";
    private static final String RUNTIME_PW = "TestAppPw_2zZ8bT6y";
    private static final String MFA_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CONTROL_TOKEN = IsolationTestSupport.randomSecretBase64();

    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "12");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("commerceos.auth.mfa-encryption-key", () -> MFA_KEY_B64);
        registry.add("commerceos.auth.csrf-hmac-key", () -> CSRF_KEY_B64);
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_B64);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CONTROL_TOKEN);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private CustomerInitializationService initializationService;

    @Autowired
    private CustomerProfileService profileService;

    @Autowired
    private CustomerAddressService addressService;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState(Instant.parse("2026-12-01T12:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void concurrentLazyInitFirstAddressDefaultSwitchesProfileUpdatesAndPrivacyRacesHaveZeroDeadlocks()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("conc@commerceos.test");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();
        AuthenticatedActor kitOwnerActor = merchantActor(s.kitroomOwner().userId());
        AuthenticatedActor loomOwnerActor = merchantActor(s.loomcraftOwner().userId());

        // 1. Concurrent lazy customer initialization for pre-4D shopper (6 threads).
        UUID pre4dShopperId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.shopper_identities (
                                id, tenant_id, normalized_email, password_hash, display_name,
                                status, verified_at, credential_version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'pre4d.conc@kitroom.example', :hash, 'Pre4D Conc',
                                'ACTIVE', now(), 1, now(), now()
                            )
                            """)
                    .param("id", pre4dShopperId)
                    .param("tid", kit.tenantId())
                    .param("hash", "$argon2id$v=19$m=16,t=2,p=1$cHJlNGQ$cHJlNGQ")
                    .update();
            return null;
        });

        AuthenticatedActor pre4dActor = shopperActor(kit.tenantId(), pre4dShopperId);
        List<Callable<UUID>> initTasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            initTasks.add(() -> suite.executeInTrustedTenantTx(
                    kit.tenantId(),
                    () -> initializationService
                            .ensureCustomerInCurrentTx(kit.tenantId(), pre4dShopperId)
                            .id()));
        }
        List<UUID> initIds = suite.runConcurrently(initTasks, Duration.ofSeconds(20));
        assertThat(initIds).hasSize(6);
        assertThat(initIds.stream().distinct().count()).isEqualTo(1);

        // 2, 3, 4. Concurrent address creation, default switching, and default-delete vs switch races.
        runConcurrentAddressScenarios(kit.tenantId(), pre4dActor, initIds.get(0));

        // 5. Concurrent profile updates with optimistic version checks -> strictly 1 succeeds on version 1.
        CustomerProfileResponse currentProfile = profileService.getProfile(pre4dActor, kit.tenantId());
        List<Callable<Outcome<CustomerProfileResponse>>> profileTasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            profileTasks.add(() -> executeCaptured(() -> profileService.updateProfile(
                    pre4dActor,
                    kit.tenantId(),
                    currentProfile.version(),
                    new UpdateCustomerProfileRequest("Name Race " + idx, null, null, null))));
        }
        List<Outcome<CustomerProfileResponse>> profileOutcomes =
                suite.runConcurrently(profileTasks, Duration.ofSeconds(20));
        assertNoDeadlock(profileOutcomes);
        assertThat(profileOutcomes.stream().filter(Outcome::succeeded).count()).isEqualTo(1);

        // 6, 7, 8, 9. Concurrent privacy submission + anonymization vs profile update / address create / duplicate
        // processing.
        AuthenticatedActor kitShopperActor =
                shopperActor(kit.tenantId(), s.kitroomShopper().userId());
        UUID kitDelReqId = runConcurrentPrivacySubmit(kit.tenantId(), kitShopperActor);

        // Race A: COMPLETE vs REJECT on pre4d customer -> strictly one binary terminal invariant, zero deadlocks.
        MockHttpServletRequest pre4dReq = new MockHttpServletRequest();
        pre4dReq.setRemoteAddr("10.1.1.99");
        UUID pre4dDelReqId = privacyRequestService
                .submitForShopper(
                        pre4dActor,
                        kit.tenantId(),
                        new SubmitPrivacyRequest(PrivacyRequestType.DELETE, "pre4d-race-del", null),
                        pre4dReq)
                .id();
        runCompleteVsRejectRace(kit.tenantId(), kitOwnerActor, initIds.get(0), pre4dDelReqId);

        // Race B: duplicate COMPLETE vs profile update vs address create vs Loomcraft simultaneous activity.
        runMixedAnonymizationAndCrossTenantRace(s, kit, loom, kitOwnerActor, kitShopperActor, kitDelReqId);

        assertThat(loomOwnerActor.userId()).isNotNull();
    }

    @Test
    void concurrentAnonymizationVsLoginPasswordResetAndEmailVerificationRacesPreserveSecurityAndZeroDeadlocks()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("c1.shopper@kitroom.example");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor kitOwnerActor = merchantActor(s.kitroomOwner().userId());

        runC1LoginVsAnonymizationAndReregister(s, kit, kitOwnerActor);
        runC2PasswordResetVsAnonymization(kit, kitOwnerActor);
        runC3EmailVerificationVsAnonymization(kit, kitOwnerActor);
    }

    private void runC1LoginVsAnonymizationAndReregister(
            DualTenantScenario s, StoreFixture kit, AuthenticatedActor kitOwnerActor) throws Exception {
        // C1: Concurrent login vs anonymization -> no active session survives completed anonymization.
        AuthenticatedActor c1Actor =
                shopperActor(kit.tenantId(), s.kitroomShopper().userId());
        MockHttpServletRequest c1Req = new MockHttpServletRequest();
        c1Req.setRemoteAddr("10.2.0.1");
        PrivacyRequestResponse c1Del = privacyRequestService.submitForShopper(
                c1Actor, kit.tenantId(), new SubmitPrivacyRequest(PrivacyRequestType.DELETE, "c1-del", null), c1Req);
        CsrfTokenBundle c1LoginCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);

        List<Outcome<Cookie>> c1Outcomes = suite.runConcurrently(
                List.of(
                        () -> executeCaptured(() -> {
                            MvcResult res = suite.mockMvc()
                                    .perform(suite.applySignedInternalHeaders(
                                            post("/api/v1/auth/login")
                                                    .header("Origin", kit.storefrontOrigin())
                                                    .header("X-CSRF-Token", c1LoginCsrf.token())
                                                    .cookie(c1LoginCsrf.cookie())
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(jsonMapper.writeValueAsString(Map.of(
                                                            "email",
                                                            "c1.shopper@kitroom.example",
                                                            "password",
                                                            "KitShopper!2026X"))),
                                            "POST",
                                            "/api/v1/auth/login",
                                            kit.primaryHost()))
                                    .andReturn();
                            assertThat(res.getResponse().getStatus()).isIn(200, 401);
                            return res.getResponse().getCookie("__Host-cos_shopper");
                        }),
                        () -> executeCaptured(() -> {
                            privacyRequestService.processForMerchant(
                                    kitOwnerActor,
                                    kit.tenantId(),
                                    c1Del.id(),
                                    new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "C1 erase"));
                            return null;
                        })),
                Duration.ofSeconds(20));
        assertNoDeadlock(c1Outcomes);
        assertIdentityAnonymizedAndSessionsRevoked(
                kit.tenantId(), s.kitroomShopper().userId());
        for (Outcome<Cookie> outcome : c1Outcomes) {
            if (outcome.succeeded() && outcome.value() != null) {
                suite.mockMvc()
                        .perform(suite.applySignedInternalHeaders(
                                get("/api/v1/account/profile")
                                        .header("Origin", kit.storefrontOrigin())
                                        .cookie(outcome.value()),
                                "GET",
                                "/api/v1/account/profile",
                                kit.primaryHost()))
                        .andExpect(status().isUnauthorized());
            }
        }

        // C5: Fresh re-registration using released email gets strictly new customer/identity IDs.
        ShopperSessionFixture c1Reborn =
                suite.registerAndVerifyShopper(kit, "c1.shopper@kitroom.example", "Reborn!2026Q", "C1 Reborn");
        assertThat(c1Reborn.userId()).isNotEqualTo(s.kitroomShopper().userId());
        assertThat(profileService
                        .getProfile(shopperActor(kit.tenantId(), c1Reborn.userId()), kit.tenantId())
                        .id())
                .isNotEqualTo(c1Del.customerId());
    }

    private void runC2PasswordResetVsAnonymization(StoreFixture kit, AuthenticatedActor kitOwnerActor)
            throws Exception {
        // C2: Password reset vs anonymization -> zero 40P01 deadlocks, erased credentials never restored.
        ShopperSessionFixture c2 =
                suite.registerAndVerifyShopper(kit, "c2.shopper@kitroom.example", "C2Start!2026", "C2 Shopper");
        AuthenticatedActor c2Actor = shopperActor(kit.tenantId(), c2.userId());
        MockHttpServletRequest c2Req = new MockHttpServletRequest();
        c2Req.setRemoteAddr("10.2.0.2");
        UUID c2DelId = privacyRequestService
                .submitForShopper(
                        c2Actor,
                        kit.tenantId(),
                        new SubmitPrivacyRequest(PrivacyRequestType.DELETE, "c2-del", null),
                        c2Req)
                .id();
        CsrfTokenBundle c2Csrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/password/reset-request")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", c2Csrf.token())
                                .cookie(c2Csrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("email", "c2.shopper@kitroom.example"))),
                        "POST",
                        "/api/v1/auth/password/reset-request",
                        kit.primaryHost()))
                .andExpect(status().isAccepted());
        String c2ResetToken = suite.authEmails()
                .lastFor("c2.shopper@kitroom.example", kit.tenantId())
                .rawToken();

        List<Outcome<Integer>> c2Outcomes = suite.runConcurrently(
                List.of(
                        () -> executeCaptured(() -> {
                            MvcResult res = suite.mockMvc()
                                    .perform(suite.applySignedInternalHeaders(
                                            post("/api/v1/auth/password/reset")
                                                    .header("Origin", kit.storefrontOrigin())
                                                    .header("X-CSRF-Token", c2Csrf.token())
                                                    .cookie(c2Csrf.cookie())
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(jsonMapper.writeValueAsString(Map.of(
                                                            "token", c2ResetToken, "newPassword", "C2Reset!2026Z"))),
                                            "POST",
                                            "/api/v1/auth/password/reset",
                                            kit.primaryHost()))
                                    .andReturn();
                            int st = res.getResponse().getStatus();
                            assertThat(st).isIn(200, 400);
                            return st;
                        }),
                        () -> executeCaptured(() -> {
                            privacyRequestService.processForMerchant(
                                    kitOwnerActor,
                                    kit.tenantId(),
                                    c2DelId,
                                    new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "C2 erase"));
                            return 200;
                        })),
                Duration.ofSeconds(20));
        assertNoDeadlock(c2Outcomes);
        assertIdentityAnonymizedAndSessionsRevoked(kit.tenantId(), c2.userId());
    }

    private void runC3EmailVerificationVsAnonymization(StoreFixture kit, AuthenticatedActor kitOwnerActor)
            throws Exception {
        // C3: Email verification vs anonymization -> zero 40P01 deadlocks, anonymized account stays unverified.
        CsrfTokenBundle c3Csrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/register")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", c3Csrf.token())
                                .cookie(c3Csrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of(
                                        "email",
                                        "c3.shopper@kitroom.example",
                                        "password",
                                        "C3Start!2026",
                                        "displayName",
                                        "C3 Unverified"))),
                        "POST",
                        "/api/v1/auth/register",
                        kit.primaryHost()))
                .andExpect(status().isAccepted());
        String c3VerifyToken = suite.authEmails()
                .lastFor("c3.shopper@kitroom.example", kit.tenantId())
                .rawToken();
        UUID c3ShopperId = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id FROM public.shopper_identities WHERE normalized_email = :e")
                        .param("e", "c3.shopper@kitroom.example")
                        .query(UUID.class)
                        .single());
        UUID c3CustId = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id FROM public.customers WHERE shopper_identity_id = :sid")
                        .param("sid", c3ShopperId)
                        .query(UUID.class)
                        .single());
        UUID c3DelReqId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.privacy_requests (
                                id, tenant_id, customer_id, shopper_identity_id, requester_email, requester_ref_hash,
                                type, status, verification_method, operation_key, request_hash,
                                verified_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :cid, :sid, 'c3.shopper@kitroom.example', repeat('a', 64),
                                'DELETE', 'VERIFIED', 'VERIFIED_EMAIL_OTP', 'c3-otp-del', repeat('b', 64),
                                now(), 1, now(), now()
                            )
                            """)
                    .param("id", c3DelReqId)
                    .param("tid", kit.tenantId())
                    .param("cid", c3CustId)
                    .param("sid", c3ShopperId)
                    .update();
            return null;
        });

        List<Outcome<Integer>> c3Outcomes = suite.runConcurrently(
                List.of(
                        () -> executeCaptured(() -> {
                            MvcResult res = suite.mockMvc()
                                    .perform(suite.applySignedInternalHeaders(
                                            post("/api/v1/auth/verify-email")
                                                    .header("Origin", kit.storefrontOrigin())
                                                    .header("X-CSRF-Token", c3Csrf.token())
                                                    .cookie(c3Csrf.cookie())
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(jsonMapper.writeValueAsString(
                                                            Map.of("token", c3VerifyToken))),
                                            "POST",
                                            "/api/v1/auth/verify-email",
                                            kit.primaryHost()))
                                    .andReturn();
                            int st = res.getResponse().getStatus();
                            assertThat(st).isIn(200, 400);
                            return st;
                        }),
                        () -> executeCaptured(() -> {
                            privacyRequestService.processForMerchant(
                                    kitOwnerActor,
                                    kit.tenantId(),
                                    c3DelReqId,
                                    new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "C3 erase"));
                            return 200;
                        })),
                Duration.ofSeconds(20));
        assertNoDeadlock(c3Outcomes);
        assertIdentityAnonymizedAndSessionsRevoked(kit.tenantId(), c3ShopperId);
    }

    private void assertIdentityAnonymizedAndSessionsRevoked(UUID tenantId, UUID shopperId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            var row = jdbcClient
                    .sql("""
                            SELECT status, display_name, password_hash, verified_at
                            FROM public.shopper_identities WHERE id = :sid
                            """)
                    .param("sid", shopperId)
                    .query((rs, n) -> Map.of(
                            "status", rs.getString("status"),
                            "name", rs.getString("display_name"),
                            "pw", rs.getString("password_hash"),
                            "verifiedAt", String.valueOf(rs.getObject("verified_at"))))
                    .single();
            assertThat(row.get("status")).isEqualTo("DISABLED");
            assertThat(row.get("name")).isEqualTo("Deleted Customer");
            assertThat(row.get("pw")).startsWith("!erased!");
            assertThat(row.get("verifiedAt")).isEqualTo("null");
            assertThat(jdbcClient
                            .sql("""
                                    SELECT count(*)::int FROM public.shopper_sessions
                                    WHERE shopper_identity_id = :sid AND revoked_at IS NULL
                                    """)
                            .param("sid", shopperId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            return null;
        });
    }

    private void runConcurrentAddressScenarios(UUID tenantId, AuthenticatedActor actor, UUID customerId)
            throws Exception {
        List<Callable<Outcome<CustomerAddressResponse>>> firstAddrTasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            firstAddrTasks.add(() -> executeCaptured(() -> addressService.createAddress(
                    actor,
                    tenantId,
                    new CreateCustomerAddressRequest(
                            "Recipient " + idx,
                            "987654321" + idx,
                            "Line " + idx,
                            null,
                            "Bengaluru",
                            "KA",
                            "560001",
                            "IN",
                            idx % 2 == 0))));
        }
        List<Outcome<CustomerAddressResponse>> addrResults =
                suite.runConcurrently(firstAddrTasks, Duration.ofSeconds(20));
        assertNoDeadlock(addrResults);
        assertThat(addrResults.stream().filter(Outcome::succeeded).count()).isEqualTo(4);
        assertDefaultAddressCountStrictlyOne(tenantId, customerId);

        List<CustomerAddressResponse> allAddresses =
                addressService.listAddresses(actor, tenantId).items();
        UUID addrA = allAddresses.get(0).id();
        UUID addrB = allAddresses.get(1).id();
        List<Callable<Outcome<CustomerAddressResponse>>> switchTasks = List.of(
                () -> executeCaptured(() -> addressService.updateAddress(
                        actor,
                        tenantId,
                        addrB,
                        1L,
                        new UpdateCustomerAddressRequest(null, null, null, null, null, null, null, null, null, true))),
                () -> executeCaptured(() -> addressService.updateAddress(
                        actor,
                        tenantId,
                        addrA,
                        1L,
                        new UpdateCustomerAddressRequest(null, null, null, null, null, null, null, null, null, true))),
                () -> executeCaptured(() -> addressService.updateAddress(
                        actor,
                        tenantId,
                        addrB,
                        2L,
                        new UpdateCustomerAddressRequest(null, null, null, null, null, null, null, null, null, true))),
                () -> executeCaptured(() -> addressService.updateAddress(
                        actor,
                        tenantId,
                        addrA,
                        2L,
                        new UpdateCustomerAddressRequest(null, null, null, null, null, null, null, null, null, true))));
        assertNoDeadlock(suite.runConcurrently(switchTasks, Duration.ofSeconds(20)));
        assertDefaultAddressCountStrictlyOne(tenantId, customerId);

        List<CustomerAddressResponse> beforeDelete =
                addressService.listAddresses(actor, tenantId).items();
        CustomerAddressResponse currentDefault = beforeDelete.stream()
                .filter(CustomerAddressResponse::defaultFlag)
                .findFirst()
                .orElseThrow();
        CustomerAddressResponse candidateOther =
                beforeDelete.stream().filter(a -> !a.defaultFlag()).findFirst().orElseThrow();
        List<Outcome<String>> deleteVsSwitch = suite.runConcurrently(
                List.of(
                        () -> executeCaptured(() -> {
                            addressService.deleteAddress(actor, tenantId, currentDefault.id());
                            return "deleted";
                        }),
                        () -> executeCaptured(() -> {
                            addressService.updateAddress(
                                    actor,
                                    tenantId,
                                    candidateOther.id(),
                                    candidateOther.version(),
                                    new UpdateCustomerAddressRequest(
                                            null, null, null, null, null, null, null, null, null, true));
                            return "switched";
                        })),
                Duration.ofSeconds(20));
        assertNoDeadlock(deleteVsSwitch);
        assertDefaultAddressCountStrictlyOne(tenantId, customerId);
    }

    private UUID runConcurrentPrivacySubmit(UUID tenantId, AuthenticatedActor kitShopperActor) throws Exception {
        List<Callable<Outcome<PrivacyRequestResponse>>> privacySubmitTasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            privacySubmitTasks.add(() -> executeCaptured(() -> {
                MockHttpServletRequest req = new MockHttpServletRequest();
                req.setRemoteAddr("10.1.1." + (10 + idx));
                return privacyRequestService.submitForShopper(
                        kitShopperActor,
                        tenantId,
                        new SubmitPrivacyRequest(PrivacyRequestType.DELETE, "race-del-" + idx, null),
                        req);
            }));
        }
        List<Outcome<PrivacyRequestResponse>> subOutcomes =
                suite.runConcurrently(privacySubmitTasks, Duration.ofSeconds(20));
        assertNoDeadlock(subOutcomes);
        List<PrivacyRequestResponse> createdPrivacy = subOutcomes.stream()
                .filter(Outcome::succeeded)
                .map(Outcome::value)
                .toList();
        assertThat(createdPrivacy).hasSize(1);
        return createdPrivacy.get(0).id();
    }

    private void runCompleteVsRejectRace(UUID tenantId, AuthenticatedActor kitOwnerActor, UUID customerId, UUID reqId)
            throws Exception {
        List<Outcome<String>> outcomes = suite.runConcurrently(
                List.of(
                        () -> executeCaptured(() -> {
                            privacyRequestService.processForMerchant(
                                    kitOwnerActor,
                                    tenantId,
                                    reqId,
                                    new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Complete wins"));
                            return "COMPLETED";
                        }),
                        () -> executeCaptured(() -> {
                            privacyRequestService.processForMerchant(
                                    kitOwnerActor,
                                    tenantId,
                                    reqId,
                                    new ProcessPrivacyRequest(PrivacyProcessingAction.REJECT, "Reject wins"));
                            return "REJECTED";
                        })),
                Duration.ofSeconds(20));
        assertNoDeadlock(outcomes);
        List<String> winners =
                outcomes.stream().filter(Outcome::succeeded).map(Outcome::value).toList();
        assertThat(winners).hasSize(1);

        String winner = winners.get(0);
        suite.executeInTrustedTenantTx(tenantId, () -> {
            String reqStatus = jdbcClient
                    .sql("SELECT status FROM public.privacy_requests WHERE id = :id")
                    .param("id", reqId)
                    .query(String.class)
                    .single();
            String custStatus = jdbcClient
                    .sql("SELECT status FROM public.customers WHERE id = :cid")
                    .param("cid", customerId)
                    .query(String.class)
                    .single();
            int outboxCount = jdbcClient
                    .sql("""
                            SELECT count(*)::int FROM public.outbox_events
                            WHERE type = 'customers.privacy.completed.v1' AND aggregate_id = :cid
                            """)
                    .param("cid", customerId.toString())
                    .query(Integer.class)
                    .single();
            assertThat(reqStatus).isEqualTo(winner);
            if ("COMPLETED".equals(winner)) {
                assertThat(custStatus).isEqualTo("ANONYMIZED");
                assertThat(outboxCount).isEqualTo(1);
            } else {
                assertThat(custStatus).isEqualTo("ACTIVE");
                assertThat(outboxCount).isZero();
            }
            return null;
        });
    }

    private void runMixedAnonymizationAndCrossTenantRace(
            DualTenantScenario s,
            StoreFixture kit,
            StoreFixture loom,
            AuthenticatedActor kitOwnerActor,
            AuthenticatedActor kitShopperActor,
            UUID kitDelReqId)
            throws Exception {
        AuthenticatedActor loomShopperActor =
                shopperActor(loom.tenantId(), s.loomcraftShopper().userId());
        CustomerProfileResponse kitProfileBeforeRace = profileService.getProfile(kitShopperActor, kit.tenantId());
        List<Outcome<String>> mixedRace = suite.runConcurrently(
                List.of(
                        () -> executeCaptured(() -> {
                            PrivacyRequestResponse r = privacyRequestService.processForMerchant(
                                    kitOwnerActor,
                                    kit.tenantId(),
                                    kitDelReqId,
                                    new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase 1"));
                            return "process-complete:" + r.idempotentReplay();
                        }),
                        () -> executeCaptured(() -> {
                            PrivacyRequestResponse r = privacyRequestService.processForMerchant(
                                    kitOwnerActor,
                                    kit.tenantId(),
                                    kitDelReqId,
                                    new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase 2"));
                            return "process-complete:" + r.idempotentReplay();
                        }),
                        () -> executeCaptured(() -> {
                            profileService.updateProfile(
                                    kitShopperActor,
                                    kit.tenantId(),
                                    kitProfileBeforeRace.version(),
                                    new UpdateCustomerProfileRequest("Racing Profile", null, null, null));
                            return "profile-updated";
                        }),
                        () -> executeCaptured(() -> {
                            addressService.createAddress(
                                    kitShopperActor,
                                    kit.tenantId(),
                                    new CreateCustomerAddressRequest(
                                            "Race Addr",
                                            "9876543210",
                                            "Race Road 1",
                                            null,
                                            "Mumbai",
                                            "MH",
                                            "400001",
                                            "IN",
                                            true));
                            return "addr-created";
                        }),
                        () -> executeCaptured(() -> {
                            profileService.updateProfile(
                                    loomShopperActor,
                                    loom.tenantId(),
                                    1L,
                                    new UpdateCustomerProfileRequest("Loom Unaffected", "9898989898", null, true));
                            return "loom-updated";
                        })),
                Duration.ofSeconds(20));
        assertNoDeadlock(mixedRace);

        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            assertThat(jdbcClient
                            .sql("SELECT status FROM public.customers WHERE id = :cid")
                            .param("cid", kitProfileBeforeRace.id())
                            .query(String.class)
                            .single())
                    .isEqualTo("ANONYMIZED");
            assertThat(jdbcClient
                            .sql("SELECT count(*)::int FROM public.customer_addresses WHERE customer_id = :cid")
                            .param("cid", kitProfileBeforeRace.id())
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("""
                                    SELECT count(*)::int FROM public.outbox_events
                                    WHERE type = 'customers.privacy.completed.v1' AND aggregate_id = :cid
                                    """)
                            .param("cid", kitProfileBeforeRace.id().toString())
                            .query(Integer.class)
                            .single())
                    .isEqualTo(1);
            return null;
        });

        assertThat(profileService.getProfile(loomShopperActor, loom.tenantId()).displayName())
                .isEqualTo("Loom Unaffected");

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        AtomicBoolean forcedRollback = new AtomicBoolean(false);
        try {
            txTemplate.execute(status -> {
                CustomerRecord c = suite.executeInTrustedTenantTx(
                        loom.tenantId(),
                        () -> initializationService.ensureCustomerInCurrentTx(
                                loom.tenantId(), s.loomcraftShopper().userId()));
                assertThat(c.displayName()).isEqualTo("Loom Unaffected");
                forcedRollback.set(true);
                throw new RuntimeException("Intentional outer TX rollback probe");
            });
        } catch (RuntimeException expected) {
            assertThat(forcedRollback.get()).isTrue();
        }
        assertThat(profileService.getProfile(loomShopperActor, loom.tenantId()).displayName())
                .isEqualTo("Loom Unaffected");
    }

    private void assertDefaultAddressCountStrictlyOne(UUID tenantId, UUID customerId) {
        Integer defaultCount = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("""
                                SELECT count(*)::int FROM public.customer_addresses
                                WHERE tenant_id = :tid AND customer_id = :cid AND default_flag = true
                                """)
                        .param("tid", tenantId)
                        .param("cid", customerId)
                        .query(Integer.class)
                        .single());
        assertThat(defaultCount).isEqualTo(1);
    }

    private static AuthenticatedActor shopperActor(UUID tenantId, UUID shopperIdentityId) {
        return new AuthenticatedActor(
                shopperIdentityId,
                AuthAudience.SHOPPER,
                AuthSessionState.AUTHENTICATED,
                tenantId,
                UUID.randomUUID(),
                Instant.now(),
                false);
    }

    private static AuthenticatedActor merchantActor(UUID merchantUserId) {
        return new AuthenticatedActor(
                merchantUserId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                Instant.now(),
                true);
    }

    private static <T> Outcome<T> executeCaptured(Callable<T> action) {
        try {
            return new Outcome<>(action.call(), null);
        } catch (Throwable ex) {
            return new Outcome<>(null, ex);
        }
    }

    private static <T> void assertNoDeadlock(List<Outcome<T>> outcomes) {
        for (Outcome<T> outcome : outcomes) {
            if (outcome.error() != null) {
                assertThat(containsSqlState(outcome.error(), "40P01"))
                        .as("Unexpected SQLSTATE 40P01 deadlock: %s", outcome.error())
                        .isFalse();
                if (!(outcome.error() instanceof CommerceOsException)) {
                    throw new AssertionError("Unexpected non-domain concurrency failure", outcome.error());
                }
            }
        }
    }

    private static boolean containsSqlState(Throwable ex, String sqlState) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlState.equals(sqlEx.getSQLState())) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private record Outcome<T>(T value, Throwable error) {
        boolean succeeded() {
            return error == null;
        }
    }
}
