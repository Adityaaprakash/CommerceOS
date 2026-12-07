package com.commerceos.customers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.commerceos.CommerceOsApplication;
import com.commerceos.customers.application.CustomerPrivacyParticipant;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.CustomerInputPolicy;
import com.commerceos.customers.domain.GuestOrderLinkingPolicy.RejectionReason;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.PlatformSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end verification of DPDP privacy request submission, idempotency, personal data export
 * foundation, erasure cascade, outbox publication, rollback atomicity, re-registration, PII
 * log/audit hygiene, and SUSPENDED tenant continuity fulfillment.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    PrivacyAndAnonymizationIntegrationTest.ParticipantTestConfig.class
})
class PrivacyAndAnonymizationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_1xF4wN9k";
    private static final String MIGRATION_PW = "TestMigPw_3kH7qV8x";
    private static final String RUNTIME_PW = "TestAppPw_7mZ2bT5y";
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

    @TestConfiguration(proxyBeanMethods = false)
    static class ParticipantTestConfig {

        @Bean
        RecordingPrivacyParticipant recordingPrivacyParticipant() {
            return new RecordingPrivacyParticipant();
        }
    }

    static final class RecordingPrivacyParticipant implements CustomerPrivacyParticipant {
        final AtomicBoolean failNext = new AtomicBoolean(false);
        final AtomicInteger callCount = new AtomicInteger(0);

        @Override
        public String participantName() {
            return "test-orders-placeholder";
        }

        @Override
        public PropagationOutcome onCustomerAnonymized(
                UUID tenantId, UUID customerId, UUID shopperIdentityId, Instant occurredAt) {
            if (failNext.compareAndSet(true, false)) {
                throw new IllegalStateException("Simulated downstream privacy participant failure");
            }
            callCount.incrementAndGet();
            return new PropagationOutcome(participantName(), PropagationStatus.DEFERRED, "deferred_to_phase_6a");
        }
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private RecordingPrivacyParticipant testParticipant;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private CustomerReadFacade customerReadFacade;

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @BeforeEach
    void resetState() throws Exception {
        testParticipant.failNext.set(false);
        testParticipant.callCount.set(0);
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void enforcesPrivacySubmissionExportRollbackCascadeAnonymizationOutboxZeroPiiLeakageAndReRegistration()
            throws Exception {
        String targetEmail = "erase.me@commerceos.test";
        String targetPhone = "9811122233";
        String secretStreet = "Erase Secret Street 42";

        DualTenantScenario s = suite.provisionDualTenantScenario(targetEmail);
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();
        ShopperSessionFixture shopper = s.kitroomShopper();
        ShopperSessionFixture secondKitShopper =
                suite.registerAndVerifyShopper(kit, "bystander@kitroom.example", "Bystander!2026", "Bystander User");

        // Populate profile phone + delivery address for Kitroom shopper.
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(
                                        "/api/v1/account/profile")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", shopper.csrfToken())
                                .header("If-Match", "1")
                                .cookie(shopper.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of(
                                        "displayName", "Asha Menon", "phone", targetPhone, "marketingConsent", true))),
                        "PATCH",
                        "/api/v1/account/profile",
                        kit.primaryHost()))
                .andExpect(status().isOk());

        suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/addresses",
                        shopper,
                        Map.of(
                                "recipientName", "Asha Menon",
                                "phone", targetPhone,
                                "line1", secretStreet,
                                "city", "Kochi",
                                "stateCode", "KL",
                                "postalCode", "682001")))
                .andExpect(status().isCreated());

        // 1. Idempotent EXPORT submission + conflict rules + IDOR + export + correction + merchant queue checks.
        assertSubmissionExportCorrectionAndQueue(s, kit, shopper, secondKitShopper, targetEmail);

        // 3. Submit DELETE, force downstream failure -> atomic rollback leaves zero partial erasure!
        MvcResult delCreate = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "DELETE", "operationKey", "op-del-1")))
                .andExpect(status().isCreated())
                .andReturn();
        String deleteId = jsonMapper
                .readTree(delCreate.getResponse().getContentAsString())
                .path("id")
                .asString();

        testParticipant.failNext.set(true);
        assertThatThrownBy(() -> privacyRequestService.processForMerchant(
                        new com.commerceos.shared.security.AuthenticatedActor(
                                s.kitroomOwner().userId(),
                                com.commerceos.shared.security.AuthAudience.MERCHANT,
                                com.commerceos.shared.security.AuthSessionState.AUTHENTICATED,
                                null,
                                UUID.randomUUID(),
                                Instant.now(),
                                true),
                        kit.tenantId(),
                        UUID.fromString(deleteId),
                        new com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest(
                                PrivacyProcessingAction.COMPLETE, "Erase requested")))
                .isInstanceOf(IllegalStateException.class);

        // Verify rollback left customer, addresses, identity, session, and privacy request intact.
        assertPreErasureStateIntact(kit.tenantId(), shopper.userId(), deleteId);

        // 4. Attach log appender and execute real DELETE completion via merchant endpoint.
        Logger customerLogger = (Logger) LoggerFactory.getLogger("com.commerceos.customers");
        ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        logAppender.start();
        customerLogger.addAppender(logAppender);
        try {
            String oldCustomerId = executeAndVerifyErasureCascade(
                    s, kit, loom, shopper, deleteId, targetEmail, targetPhone, secretStreet, logAppender);

            // 6. Re-registration with old email in Kitroom creates a clean fresh customer record,
            // and never inherits anonymized historical customer associations or excluded guest orders.
            ShopperSessionFixture reregistered =
                    suite.registerAndVerifyShopper(kit, targetEmail, "Reborn!2026Z", "Asha Reborn");
            MvcResult rebornProfile = suite.mockMvc()
                    .perform(shopperGet(kit, "/api/v1/account/profile", reregistered))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.displayName").value("Asha Reborn"))
                    .andReturn();
            String rebornCustomerId = jsonMapper
                    .readTree(rebornProfile.getResponse().getContentAsString())
                    .path("id")
                    .asString();
            assertThat(rebornCustomerId).isNotEqualTo(oldCustomerId);

            var oldOrderConflict = customerReadFacade.evaluateGuestOrderLinking(
                    kit.tenantId(), reregistered.userId(), targetEmail, UUID.fromString(oldCustomerId), false);
            assertThat(oldOrderConflict.eligible()).isFalse();
            assertThat(oldOrderConflict.reason()).isEqualTo(RejectionReason.EXISTING_CUSTOMER_CONFLICT);

            var excludedOrder = customerReadFacade.evaluateGuestOrderLinking(
                    kit.tenantId(), reregistered.userId(), targetEmail, null, true);
            assertThat(excludedOrder.eligible()).isFalse();
            assertThat(excludedOrder.reason()).isEqualTo(RejectionReason.HISTORICAL_ORDER_EXCLUDED);

            // 7. SUSPENDED tenant continuity DPDP erasure rejects unauthorized actors and succeeds for stepped-up
            // PLATFORM operators.
            verifySuspendedContinuityErasure(s, kit, secondKitShopper);
        } finally {
            customerLogger.detachAppender(logAppender);
        }
    }

    private void assertSubmissionExportCorrectionAndQueue(
            DualTenantScenario s,
            StoreFixture kit,
            ShopperSessionFixture shopper,
            ShopperSessionFixture secondKitShopper,
            String targetEmail)
            throws Exception {
        MvcResult exportCreate = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "EXPORT", "operationKey", "op-export-1")))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replay", "false"))
                .andExpect(jsonPath("$.status").value("VERIFIED"))
                .andReturn();
        String exportId = jsonMapper
                .readTree(exportCreate.getResponse().getContentAsString())
                .path("id")
                .asString();

        suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "EXPORT", "operationKey", "op-export-1")))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andExpect(jsonPath("$.id").value(exportId));
        suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "DELETE", "operationKey", "op-export-1")))
                .andExpect(status().isConflict());
        suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "EXPORT", "operationKey", "op-export-2")))
                .andExpect(status().isConflict());

        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/privacy-requests/" + exportId, secondKitShopper))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/privacy-requests/" + exportId + "/export", secondKitShopper))
                .andExpect(status().isNotFound());

        MvcResult exportPayload = suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/privacy-requests/" + exportId + "/export", shopper))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.coveredModules[1]").value("customers"))
                .andExpect(jsonPath("$.coveredModules[5]").value("carts"))
                .andExpect(jsonPath("$.coveredModules[6]").value("checkout_quotes"))
                .andExpect(jsonPath("$.coveredModules[7]").value("orders"))
                .andExpect(jsonPath("$.deferredFutureModules[0]").value("payments"))
                .andExpect(jsonPath("$.profile.normalizedEmail").value(targetEmail))
                .andExpect(jsonPath("$.addresses.length()").value(1))
                .andExpect(jsonPath("$.identitySummary.emailVerified").value(true))
                .andReturn();
        assertThat(exportPayload.getResponse().getContentAsString()).doesNotContain("$argon2id");

        suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "CORRECTION", "operationKey", "op-corr-bad", "correctionNote", "  ")))
                .andExpect(status().isUnprocessableContent());
        MvcResult corrCreate = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of(
                                "type",
                                "CORRECTION",
                                "operationKey",
                                "op-corr-1",
                                "correctionNote",
                                "Correct spelling")))
                .andExpect(status().isCreated())
                .andReturn();
        String corrId = jsonMapper
                .readTree(corrCreate.getResponse().getContentAsString())
                .path("id")
                .asString();
        String preErasureCorrHash = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT request_hash FROM public.privacy_requests WHERE id = :id")
                        .param("id", UUID.fromString(corrId))
                        .query(String.class)
                        .single());
        assertThat(preErasureCorrHash).hasSize(64);
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/privacy-requests/" + corrId + "/export", shopper))
                .andExpect(status().isConflict());

        // Issue a password reset token prior to erasure to verify erasure revokes it and blocks reuse.
        var resetCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/password/reset-request")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", resetCsrf.token())
                                .cookie(resetCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("email", targetEmail))),
                        "POST",
                        "/api/v1/auth/password/reset-request",
                        kit.primaryHost()))
                .andExpect(status().isAccepted());
        String preErasureResetToken =
                suite.authEmails().lastFor(targetEmail, kit.tenantId()).rawToken();
        assertThat(preErasureResetToken).isNotBlank();

        suite.mockMvc()
                .perform(merchantPost(
                        s.kitroomOwner(),
                        kit.tenantId(),
                        "/api/v1/merchant/privacy-requests/" + corrId + "/process",
                        Map.of("action", "REJECT")))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantPost(
                        s.kitroomOwner(),
                        kit.tenantId(),
                        "/api/v1/merchant/privacy-requests/" + exportId + "/process",
                        Map.of("action", "COMPLETE", "decisionReason", "Export verified and ready")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.decision").value("FULFILLED"));
    }

    private void assertPreErasureStateIntact(UUID tenantId, UUID shopperId, String deleteId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            assertThat(jdbcClient
                            .sql("SELECT status FROM public.customers WHERE shopper_identity_id = :sid")
                            .param("sid", shopperId)
                            .query(String.class)
                            .single())
                    .isEqualTo("ACTIVE");
            assertThat(jdbcClient
                            .sql(
                                    "SELECT count(*)::int FROM public.customer_addresses WHERE recipient_name = 'Asha Menon'")
                            .query(Integer.class)
                            .single())
                    .isEqualTo(1);
            assertThat(jdbcClient
                            .sql("SELECT status FROM public.shopper_identities WHERE id = :sid")
                            .param("sid", shopperId)
                            .query(String.class)
                            .single())
                    .isEqualTo("ACTIVE");
            assertThat(jdbcClient
                            .sql("SELECT status FROM public.privacy_requests WHERE id = :id")
                            .param("id", UUID.fromString(deleteId))
                            .query(String.class)
                            .single())
                    .isEqualTo("VERIFIED");
            return null;
        });
    }

    private String executeAndVerifyErasureCascade(
            DualTenantScenario s,
            StoreFixture kit,
            StoreFixture loom,
            ShopperSessionFixture shopper,
            String deleteId,
            String targetEmail,
            String targetPhone,
            String secretStreet,
            ListAppender<ILoggingEvent> logAppender)
            throws Exception {
        suite.mockMvc()
                .perform(merchantPost(
                        s.kitroomOwner(),
                        kit.tenantId(),
                        "/api/v1/merchant/privacy-requests/" + deleteId + "/process",
                        Map.of("action", "COMPLETE", "decisionReason", "DPDP erasure approved")))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "false"))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.propagationSummary.addressesDeleted").value(1))
                .andExpect(jsonPath("$.propagationSummary.customerAnonymized").value(true))
                .andExpect(jsonPath("$.propagationSummary.identityAnonymized").value(true));

        suite.mockMvc()
                .perform(merchantPost(
                        s.kitroomOwner(),
                        kit.tenantId(),
                        "/api/v1/merchant/privacy-requests/" + deleteId + "/process",
                        Map.of("action", "COMPLETE", "decisionReason", "Duplicate click")))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"));
        assertThat(testParticipant.callCount.get()).isEqualTo(1);

        suite.mockMvc()
                .perform(merchantPost(
                        s.kitroomOwner(),
                        kit.tenantId(),
                        "/api/v1/merchant/privacy-requests/" + deleteId + "/process",
                        Map.of("action", "REJECT", "decisionReason", "Too late")))
                .andExpect(status().isConflict());

        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/profile", shopper))
                .andExpect(status().isUnauthorized());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/customers?q=asha")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));

        int processed = outboxCoordinator.processTenantOnce(kit.tenantId(), "privacy-test-worker");
        assertThat(processed).isGreaterThanOrEqualTo(2);

        String oldCustomerId = assertErasedDbAndZeroPiiLeakage(
                kit.tenantId(), shopper.userId(), targetEmail, targetPhone, secretStreet);

        // Erased identity cannot log in via old email OR synthetic anonymized email (401, never HTTP 500),
        // and pre-erasure password reset tokens are revoked and fail closed.
        var loginCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/login")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", loginCsrf.token())
                                .cookie(loginCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of(
                                        "email",
                                        "anonymized-" + shopper.userId() + "@anonymized.invalid",
                                        "password",
                                        "TestPass!2026"))),
                        "POST",
                        "/api/v1/auth/login",
                        kit.primaryHost()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        String resetToken =
                suite.authEmails().lastFor(targetEmail, kit.tenantId()).rawToken();
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/password/reset")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", loginCsrf.token())
                                .cookie(loginCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("token", resetToken, "newPassword", "ResetAttempt!2026"))),
                        "POST",
                        "/api/v1/auth/password/reset",
                        kit.primaryHost()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OR_EXPIRED_TOKEN"));

        for (ILoggingEvent evt : logAppender.list) {
            assertThat(evt.getFormattedMessage())
                    .doesNotContain(targetEmail)
                    .doesNotContain(targetPhone)
                    .doesNotContain(secretStreet);
        }

        suite.mockMvc()
                .perform(shopperGet(loom, "/api/v1/account/profile", s.loomcraftShopper()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.normalizedEmail").value(targetEmail))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        return oldCustomerId;
    }

    private String assertErasedDbAndZeroPiiLeakage(
            UUID tenantId, UUID shopperId, String targetEmail, String targetPhone, String secretStreet) {
        return suite.executeInTrustedTenantTx(tenantId, () -> {
            var row = jdbcClient
                    .sql("""
                            SELECT id, normalized_email, display_name, phone,
                                   status, marketing_consent, anonymized_at
                            FROM public.customers WHERE shopper_identity_id = :sid
                            """)
                    .param("sid", shopperId)
                    .query((rs, n) -> Map.of(
                            "id", rs.getObject("id", UUID.class).toString(),
                            "email", String.valueOf(rs.getString("normalized_email")),
                            "name", rs.getString("display_name"),
                            "phone", String.valueOf(rs.getString("phone")),
                            "status", rs.getString("status"),
                            "consent", rs.getBoolean("marketing_consent"),
                            "anonAt", String.valueOf(rs.getObject("anonymized_at"))))
                    .single();
            assertThat(row.get("status")).isEqualTo("ANONYMIZED");
            assertThat(row.get("name")).isEqualTo("Deleted Customer");
            assertThat(row.get("email")).isEqualTo("null");
            assertThat(row.get("phone")).isEqualTo("null");
            assertThat(row.get("consent")).isEqualTo(false);
            assertThat(row.get("anonAt")).isNotEqualTo("null");

            UUID oldCustomerUuid = UUID.fromString((String) row.get("id"));
            assertThat(jdbcClient
                            .sql("SELECT count(*)::int FROM public.customer_addresses WHERE customer_id = :cid")
                            .param("cid", oldCustomerUuid)
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("""
                                    SELECT count(*)::int FROM public.privacy_requests
                                    WHERE customer_id = :cid
                                      AND (requester_email IS NOT NULL OR requested_details IS NOT NULL)
                                    """)
                            .param("cid", oldCustomerUuid)
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("""
                                    SELECT count(*)::int FROM public.shopper_sessions
                                    WHERE shopper_identity_id = :sid AND revoked_at IS NULL
                                    """)
                            .param("sid", shopperId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("""
                                    SELECT state FROM public.outbox_events
                                    WHERE type = 'customers.privacy.completed.v1' AND aggregate_id = :cid
                                    ORDER BY created_at DESC LIMIT 1
                                    """)
                            .param("cid", (String) row.get("id"))
                            .query(String.class)
                            .single())
                    .isEqualTo("PUBLISHED");

            List<String> reqRefs = jdbcClient
                    .sql("""
                            SELECT requester_ref_hash FROM public.privacy_requests
                            WHERE customer_id = :cid
                            """)
                    .param("cid", oldCustomerUuid)
                    .query(String.class)
                    .list();
            String unsaltedEmailSha =
                    CustomerInputPolicy.sha256Hex(tenantId + "|" + oldCustomerUuid + "|" + targetEmail);
            for (String ref : reqRefs) {
                assertThat(ref).hasSize(64).isNotEqualTo(unsaltedEmailSha);
            }

            String erasedPasswordHash = jdbcClient
                    .sql("SELECT password_hash FROM public.shopper_identities WHERE id = :sid")
                    .param("sid", shopperId)
                    .query(String.class)
                    .single();
            assertThat(erasedPasswordHash).startsWith("!erased!");

            List<String> payloads = jdbcClient.sql("""
                            SELECT safe_payload::text FROM public.outbox_events
                            WHERE type = 'customers.privacy.completed.v1'
                            UNION ALL
                            SELECT safe_diff::text FROM public.audit_logs
                            WHERE action LIKE 'PRIVACY_%'
                            """).query(String.class).list();
            for (String p : payloads) {
                assertThat(p)
                        .doesNotContain(targetEmail)
                        .doesNotContain(targetPhone)
                        .doesNotContain(secretStreet);
            }
            return (String) row.get("id");
        });
    }

    private void verifySuspendedContinuityErasure(
            DualTenantScenario s, StoreFixture kit, ShopperSessionFixture secondKitShopper) throws Exception {
        MvcResult bystanderDelete = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        secondKitShopper,
                        Map.of("type", "DELETE", "operationKey", "op-bystander-del")))
                .andExpect(status().isCreated())
                .andReturn();
        UUID bystanderReqId = UUID.fromString(jsonMapper
                .readTree(bystanderDelete.getResponse().getContentAsString())
                .path("id")
                .asString());

        tenantProvisioningService.updateTenantStatus(
                kit.tenantId(), TenantStatus.SUSPENDED, "Suspended tenant DPDP check");
        suite.mockMvc()
                .perform(merchantPost(
                        s.kitroomOwner(),
                        kit.tenantId(),
                        "/api/v1/merchant/privacy-requests/" + bystanderReqId + "/process",
                        Map.of("action", "COMPLETE")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_SUSPENDED"));

        AuthenticatedActor spoofedMerchantActor = new AuthenticatedActor(
                s.kitroomOwner().userId(),
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                suite.clock().instant(),
                true);
        assertThatThrownBy(() -> privacyRequestService.processContinuityPrivacyRequest(
                        spoofedMerchantActor,
                        kit.tenantId(),
                        bystanderReqId,
                        PrivacyProcessingAction.COMPLETE,
                        "Spoofed continuity attempt"))
                .isInstanceOf(CommerceOsException.class);

        AuthenticatedActor stalePlatformActor = new AuthenticatedActor(
                s.platformRequester().userId(),
                AuthAudience.PLATFORM,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                suite.clock().instant().minusSeconds(3600),
                true);
        assertThatThrownBy(() -> privacyRequestService.processContinuityPrivacyRequest(
                        stalePlatformActor,
                        kit.tenantId(),
                        bystanderReqId,
                        PrivacyProcessingAction.COMPLETE,
                        "Stale step-up continuity attempt"))
                .isInstanceOf(CommerceOsException.class);

        PlatformSessionFixture steppedUpPlatform = suite.stepUpPlatform(s.platformRequester());
        AuthenticatedActor freshPlatformActor = new AuthenticatedActor(
                steppedUpPlatform.userId(),
                AuthAudience.PLATFORM,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                suite.clock().instant(),
                true);
        var continuityResp = privacyRequestService.processContinuityPrivacyRequest(
                freshPlatformActor,
                kit.tenantId(),
                bystanderReqId,
                PrivacyProcessingAction.COMPLETE,
                "Legal DPDP obligation on suspended tenant");
        assertThat(continuityResp.status().name()).isEqualTo("COMPLETED");
        assertThat(continuityResp.processedBy()).isEqualTo("platform:" + steppedUpPlatform.userId());
    }

    private MockHttpServletRequestBuilder shopperGet(StoreFixture store, String path, ShopperSessionFixture session) {
        return suite.applySignedInternalHeaders(
                get(path).header("Origin", store.storefrontOrigin()).cookie(session.sessionCookie()),
                "GET",
                path,
                store.primaryHost());
    }

    private MockHttpServletRequestBuilder merchantPost(
            MerchantSessionFixture merchant, UUID tenantId, String path, Object body) throws Exception {
        return post(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", merchant.csrfToken())
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(merchant.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
    }
}
