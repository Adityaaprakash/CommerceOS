package com.commerceos.isolation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.isolation.IsolationTestSupport.MutableIsolationClock;
import com.commerceos.isolation.TenantIsolationSuite.CreateInvitationResponse;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.TenantDbSnapshot;
import com.commerceos.platformops.application.SupportGrantGuard;
import com.commerceos.platformops.application.SupportScope;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.SystemRole;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Milestone I adversarial cross-tenant IDOR, authentication pool separation, concurrent multi-tab
 * workspace isolation, authorization-to-mutation race, last-owner, dynamic MFA, invitation, and
 * support-grant integration gate backed by {@link TenantIsolationSuite}.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class Milestone1AdversarialIsolationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_2aQ9xM4v";
    private static final String MIGRATION_PW = "TestMigPw_6nR3wL8k";
    private static final String RUNTIME_PW = "TestAppPw_9zH1tB5y";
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

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private MutableIsolationClock clock;

    @Autowired
    private MerchantAuthorizationGuard authorizationGuard;

    @Autowired
    private org.springframework.jdbc.core.simple.JdbcClient jdbcClient;

    @Autowired
    private com.commerceos.tenancy.internal.persistence.RbacJdbcRepository rbacRepository;

    @Autowired
    private SupportGrantGuard supportGrantGuard;

    @Autowired
    private AuditRecorder auditRecorder;

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    enum IdorVector {
        SHOPPER_SESSION_CROSS_STORE,
        SHOPPER_VERIFY_TOKEN_CROSS_STORE,
        SHOPPER_RESET_TOKEN_CROSS_STORE,
        SHOPPER_LOGOUT_CROSS_STORE,
        STAFF_LIST_CROSS_TENANT,
        STAFF_ROLE_PATCH_CROSS_TENANT_MEMBERSHIP_ID,
        STAFF_REVOKE_CROSS_TENANT_MEMBERSHIP_ID,
        STAFF_INVITE_LIST_INSUFFICIENT_ROLE_OR_CROSS_TENANT,
        STAFF_INVITE_CREATE_LOW_PRIVILEGE_TENANT,
        STAFF_INVITE_REVOKE_CROSS_TENANT_INVITE_ID,
        STAFF_INVITE_ACCEPT_CONFLICTING_TENANT_HEADER,
        SUPPORT_GRANT_CROSS_TENANT_GUARD,
        AUDIT_RECORD_CROSS_TENANT_CONTEXT_MISMATCH,
        OUTBOX_COMPLETE_TAMPERED_TENANT_CLAIM
    }

    @FunctionalInterface
    private interface VectorExecutor {
        void execute(DualTenantScenario s, CreateInvitationResponse kitInvite, CreateInvitationResponse loomInvite)
                throws Exception;
    }

    static Stream<IdorVector> idorVectors() {
        return Stream.of(IdorVector.values());
    }

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState(Instant.parse("2026-11-30T10:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @ParameterizedTest(name = "Cross-tenant IDOR vector: {0}")
    @MethodSource("idorVectors")
    void parameterizedCrossTenantIdorAndStateInvariantsEnforced(IdorVector vector) throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("shared.shopper@commerceos.test");
        CreateInvitationResponse loomInvite = suite.createInvitation(
                s.loomcraftOwner(),
                s.loomcraft().tenantId(),
                "pending.loom@commerceos.test",
                SystemRole.FULFILMENT,
                List.of());
        CreateInvitationResponse kitInvite = suite.createInvitation(
                s.kitroomOwner(), s.kitroom().tenantId(), "pending.kit@commerceos.test", SystemRole.CATALOG, List.of());

        TenantDbSnapshot kitBefore = suite.snapshotTenantState(
                POSTGRES.getJdbcUrl(), MIGRATION_PW, s.kitroom().tenantId());
        TenantDbSnapshot loomBefore = suite.snapshotTenantState(
                POSTGRES.getJdbcUrl(), MIGRATION_PW, s.loomcraft().tenantId());

        Map<IdorVector, VectorExecutor> dispatch = buildIdorDispatch();
        dispatch.get(vector).execute(s, kitInvite, loomInvite);

        Set<IdorVector> kitMutationVectors = Set.of(
                IdorVector.OUTBOX_COMPLETE_TAMPERED_TENANT_CLAIM,
                IdorVector.AUDIT_RECORD_CROSS_TENANT_CONTEXT_MISMATCH,
                IdorVector.SHOPPER_VERIFY_TOKEN_CROSS_STORE,
                IdorVector.SHOPPER_RESET_TOKEN_CROSS_STORE);
        if (!kitMutationVectors.contains(vector)) {
            TenantDbSnapshot kitAfter = suite.snapshotTenantState(
                    POSTGRES.getJdbcUrl(), MIGRATION_PW, s.kitroom().tenantId());
            suite.assertCoreEntityStateUnchanged(kitBefore, kitAfter);
        }
        Set<IdorVector> loomIgnoreVectors =
                Set.of(IdorVector.SHOPPER_VERIFY_TOKEN_CROSS_STORE, IdorVector.OUTBOX_COMPLETE_TAMPERED_TENANT_CLAIM);
        if (!loomIgnoreVectors.contains(vector)) {
            TenantDbSnapshot loomAfter = suite.snapshotTenantState(
                    POSTGRES.getJdbcUrl(), MIGRATION_PW, s.loomcraft().tenantId());
            suite.assertCoreEntityStateUnchanged(loomBefore, loomAfter);
        }
    }

    private Map<IdorVector, VectorExecutor> buildIdorDispatch() {
        return Map.ofEntries(
                Map.entry(IdorVector.SHOPPER_SESSION_CROSS_STORE, (s, k, l) -> verifyShopperSessionCrossStoreIdor(s)),
                Map.entry(
                        IdorVector.SHOPPER_VERIFY_TOKEN_CROSS_STORE,
                        (s, k, l) -> verifyShopperVerifyTokenCrossStore(s)),
                Map.entry(
                        IdorVector.SHOPPER_RESET_TOKEN_CROSS_STORE, (s, k, l) -> verifyShopperResetTokenCrossStore(s)),
                Map.entry(IdorVector.SHOPPER_LOGOUT_CROSS_STORE, (s, k, l) -> verifyShopperLogoutCrossStore(s)),
                Map.entry(IdorVector.STAFF_LIST_CROSS_TENANT, (s, k, l) -> verifyStaffListCrossTenantDenied(s)),
                Map.entry(
                        IdorVector.STAFF_ROLE_PATCH_CROSS_TENANT_MEMBERSHIP_ID,
                        (s, k, l) -> verifyStaffRolePatchCrossTenantIdor(s)),
                Map.entry(
                        IdorVector.STAFF_REVOKE_CROSS_TENANT_MEMBERSHIP_ID,
                        (s, k, l) -> verifyStaffRevokeCrossTenantIdor(s)),
                Map.entry(
                        IdorVector.STAFF_INVITE_LIST_INSUFFICIENT_ROLE_OR_CROSS_TENANT,
                        (s, k, l) -> verifyInviteListIsolation(s)),
                Map.entry(
                        IdorVector.STAFF_INVITE_CREATE_LOW_PRIVILEGE_TENANT,
                        (s, k, l) -> verifyInviteCreateLowPrivilegeTenantDenied(s)),
                Map.entry(
                        IdorVector.STAFF_INVITE_REVOKE_CROSS_TENANT_INVITE_ID,
                        (s, k, l) -> verifyInviteRevokeCrossTenantIdor(s, l)),
                Map.entry(
                        IdorVector.STAFF_INVITE_ACCEPT_CONFLICTING_TENANT_HEADER,
                        (s, k, l) -> verifyInviteAcceptConflictingHeader(s, k)),
                Map.entry(
                        IdorVector.SUPPORT_GRANT_CROSS_TENANT_GUARD,
                        (s, k, l) -> verifySupportGrantCrossTenantDenied(s)),
                Map.entry(
                        IdorVector.AUDIT_RECORD_CROSS_TENANT_CONTEXT_MISMATCH,
                        (s, k, l) -> verifyAuditContextMismatchDenied(s)),
                Map.entry(
                        IdorVector.OUTBOX_COMPLETE_TAMPERED_TENANT_CLAIM,
                        (s, k, l) -> verifyOutboxClaimCrossTenantTamperRejected(s)));
    }

    @Test
    void identityPoolsEnforceCredentialSessionCsrfTokenAndSameEmailShopperSeparation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("same.user@commerceos.test");

        // Register a same-email shopper in a third verification state on Loomcraft and test password reset isolation.
        CsrfTokenBundle kitCsrf = suite.fetchCsrf(s.kitroom().storefrontOrigin(), s.kitroom());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/password/reset-request")
                                .header("Origin", s.kitroom().storefrontOrigin())
                                .header("X-CSRF-Token", kitCsrf.token())
                                .cookie(kitCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("email", "same.user@commerceos.test"))),
                        "POST",
                        "/api/v1/auth/password/reset-request",
                        s.kitroom().primaryHost()))
                .andExpect(status().isAccepted());

        AuthEmailDeliveryPort.AuthEmailMessage resetMsg = suite.authEmails()
                .lastFor("same.user@commerceos.test", s.kitroom().tenantId());

        // Legitimate Kitroom reset revokes Kitroom session ONLY, leaving Loomcraft shopper active & unchanged.
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/password/reset")
                                .header("Origin", s.kitroom().storefrontOrigin())
                                .header("X-CSRF-Token", kitCsrf.token())
                                .cookie(kitCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("token", resetMsg.rawToken(), "newPassword", "KitNewPass!2026Z"))),
                        "POST",
                        "/api/v1/auth/password/reset",
                        s.kitroom().primaryHost()))
                .andExpect(status().isOk());

        // Old Kitroom shopper session is now revoked; Loomcraft shopper session remains authenticated!
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/auth/session")
                                .header("Origin", s.kitroom().storefrontOrigin())
                                .cookie(s.kitroomShopper().sessionCookie()),
                        "GET",
                        "/api/v1/auth/session",
                        s.kitroom().primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));

        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/auth/session")
                                .header("Origin", s.loomcraft().storefrontOrigin())
                                .cookie(s.loomcraftShopper().sessionCookie()),
                        "GET",
                        "/api/v1/auth/session",
                        s.loomcraft().primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(
                        jsonPath("$.userId").value(s.loomcraftShopper().userId().toString()));

        // Cross-audience credential & session separation + client X-Tenant-Id smuggling defense (Finding F-01).
        String sameEmail = "cross.pool@commerceos.test";
        suite.registerAndVerifyShopper(s.kitroom(), sameEmail, "ShopPool!2026A", "Pool Shopper");
        suite.registerAndVerifyMerchant(sameEmail, "MerchPool!2026B", "Pool Merchant");
        suite.provisionPlatformOperator(sameEmail, "PlatPool!2026C", "Pool Platform");

        CsrfTokenBundle merchCsrf = suite.fetchCsrf(TenantIsolationSuite.MERCHANT_ORIGIN, null);
        suite.mockMvc()
                .perform(post("/api/v1/auth/login")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", merchCsrf.token())
                        .cookie(merchCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", sameEmail, "password", "ShopPool!2026A"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        CsrfTokenBundle platCsrf = suite.fetchCsrf(TenantIsolationSuite.PLATFORM_ORIGIN, null);
        suite.mockMvc()
                .perform(post("/api/v1/auth/login")
                        .header("Origin", TenantIsolationSuite.PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", platCsrf.token())
                        .cookie(platCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", sameEmail, "password", "MerchPool!2026B"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        // Blank + UUID multi-header X-Tenant-Id smuggling on storefront must fail closed (403 TENANCY_NOT_RESOLVED).
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/auth/session")
                                .header("Origin", s.kitroom().storefrontOrigin())
                                .header("X-Tenant-Id", "")
                                .header("X-Tenant-Id", s.loomcraft().tenantId().toString()),
                        "GET",
                        "/api/v1/auth/session",
                        s.kitroom().primaryHost()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));
    }

    @Test
    void concurrentMultiTabWorkspacesAuthorizationRacesDynamicMfaAndLastOwnerInvariantsHold() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("conc.shopper@commerceos.test");
        suite.stepUpMerchant(s.sharedMerchant());

        // 1. Concurrent multi-tab requests under the same shared merchant session (Kitroom OWNER vs Loomcraft CATALOG).
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final boolean useKitroom = (i % 2 == 0);
            tasks.add(() -> {
                if (useKitroom) {
                    return suite.mockMvc()
                            .perform(get("/api/v1/merchant/staff")
                                    .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                                    .header(
                                            "X-Tenant-Id",
                                            s.kitroom().tenantId().toString())
                                    .cookie(s.sharedMerchant().sessionCookie()))
                            .andReturn()
                            .getResponse()
                            .getStatus();
                }
                return suite.mockMvc()
                        .perform(get("/api/v1/merchant/staff")
                                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                                .header("X-Tenant-Id", s.loomcraft().tenantId().toString())
                                .cookie(s.sharedMerchant().sessionCookie()))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
        }
        List<Integer> statuses = suite.runConcurrently(tasks, Duration.ofSeconds(15));
        assertThat(statuses).containsExactly(200, 403, 200, 403, 200, 403);

        // 2. Concurrent last-owner protection: attempt to simultaneously revoke both Kitroom OWNERS.
        List<Callable<Integer>> lastOwnerRaces = List.of(
                () -> suite.mockMvc()
                        .perform(delete("/api/v1/merchant/staff/" + s.sharedKitroomMembershipId())
                                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                                .header("X-Tenant-Id", s.kitroom().tenantId().toString())
                                .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                                .cookie(s.kitroomOwner().sessionCookie()))
                        .andReturn()
                        .getResponse()
                        .getStatus(),
                () -> {
                    MvcResult listRes = suite.mockMvc()
                            .perform(get("/api/v1/merchant/staff")
                                    .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                                    .header(
                                            "X-Tenant-Id",
                                            s.kitroom().tenantId().toString())
                                    .cookie(s.sharedMerchant().sessionCookie()))
                            .andReturn();
                    JsonNode staff = jsonMapper
                            .readTree(listRes.getResponse().getContentAsString())
                            .path("members");
                    UUID ownerMembershipId = null;
                    for (JsonNode member : staff) {
                        if (member.path("merchantUserId")
                                .asString()
                                .equals(s.kitroomOwner().userId().toString())) {
                            ownerMembershipId =
                                    UUID.fromString(member.path("membershipId").asString());
                        }
                    }
                    return suite.mockMvc()
                            .perform(delete("/api/v1/merchant/staff/" + ownerMembershipId)
                                    .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                                    .header(
                                            "X-Tenant-Id",
                                            s.kitroom().tenantId().toString())
                                    .header("X-CSRF-Token", s.sharedMerchant().csrfToken())
                                    .cookie(s.sharedMerchant().sessionCookie()))
                            .andReturn()
                            .getResponse()
                            .getStatus();
                });
        List<Integer> ownerRaceStatuses = suite.runConcurrently(lastOwnerRaces, Duration.ofSeconds(15));
        assertThat(ownerRaceStatuses).contains(200);
        assertThat(ownerRaceStatuses).allMatch(st -> st == 200 || st == 403 || st == 409);

        // Verify exactly 1 active OWNER survives in PostgreSQL, and attempting to revoke the surviving OWNER
        // returns 409 LAST_OWNER_CONFLICT.
        int remainingOwners = countActiveOwners(s.kitroom().tenantId());
        assertThat(remainingOwners).isEqualTo(1);
        MerchantSessionFixture survivingOwner =
                ownerRaceStatuses.getFirst() == 200 ? s.kitroomOwner() : s.sharedMerchant();
        UUID survivingMembershipId = ownerRaceStatuses.getFirst() == 200
                ? lookupMembershipId(s.kitroom().tenantId(), s.kitroomOwner().userId())
                : s.sharedKitroomMembershipId();
        suite.stepUpMerchant(survivingOwner);
        suite.mockMvc()
                .perform(delete("/api/v1/merchant/staff/" + survivingMembershipId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.kitroom().tenantId().toString())
                        .header("X-CSRF-Token", survivingOwner.csrfToken())
                        .cookie(survivingOwner.sessionCookie()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LAST_OWNER_CONFLICT"));

        // Verify nested REQUIRES_NEW tenant suspension switches cleanly and resumes outer tenant context.
        suite.executeInTrustedTenantTx(s.kitroom().tenantId(), () -> {
            UUID innerTenant = suite.executeInNewTrustedTenantTx(
                    s.loomcraft().tenantId(),
                    com.commerceos.shared.tenancy.TenantContextHolder::requireCurrentTenantId);
            assertThat(innerTenant).isEqualTo(s.loomcraft().tenantId());
            assertThat(com.commerceos.shared.tenancy.TenantContextHolder.requireCurrentTenantId())
                    .isEqualTo(s.kitroom().tenantId());
            return null;
        });

        verifyDynamicMfaPromotionAndStepUpExpiry(s, survivingOwner);
    }

    private void verifyDynamicMfaPromotionAndStepUpExpiry(DualTenantScenario s, MerchantSessionFixture survivingOwner)
            throws Exception {
        MerchantSessionFixture supportUser = s.kitroomSupport();
        AuthenticatedActor staleSupportActor = new AuthenticatedActor(
                supportUser.userId(),
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                null,
                false);
        assertThat(authorizationGuard
                        .authorizeWorkspaceAccess(staleSupportActor, s.kitroom().tenantId())
                        .systemRole())
                .isEqualTo(SystemRole.FULFILMENT);

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/staff/" + s.kitroomSupportMembershipId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.kitroom().tenantId().toString())
                        .header("X-CSRF-Token", survivingOwner.csrfToken())
                        .header("If-Match", "\"1\"")
                        .cookie(survivingOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("systemRole", "FINANCE", "extraPermissions", List.of()))))
                .andExpect(status().isOk());

        assertThatThrownBy(() -> authorizationGuard.authorizeWorkspaceAccess(
                        staleSupportActor, s.kitroom().tenantId()))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.MFA_ENROLL_REQUIRED));

        clock.advance(Duration.ofMinutes(11));
        suite.mockMvc()
                .perform(post("/api/v1/merchant/staff/invitations")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.kitroom().tenantId().toString())
                        .header("X-CSRF-Token", survivingOwner.csrfToken())
                        .cookie(survivingOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email", "expired.stepup@commerceos.test",
                                "systemRole", "CATALOG",
                                "extraPermissions", List.of()))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));
    }

    @Test
    void supportGrantConcurrencyFourEyesAndDualAuditRedactionEnforced() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("audit.shopper@commerceos.test");

        // Concurrent support grant access vs immediate revocation preserves linearization.
        suite.stepUpPlatform(s.platformApprover());
        AtomicInteger accessSuccesses = new AtomicInteger();
        AtomicInteger accessDenied = new AtomicInteger();

        AuthenticatedActor ops1Actor = new AuthenticatedActor(
                s.platformRequester().userId(),
                AuthAudience.PLATFORM,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);

        List<Callable<String>> grantRaces = List.of(
                () -> {
                    try {
                        supportGrantGuard.executeWithSupportGrant(
                                ops1Actor,
                                s.kitroomGrantId(),
                                s.kitroom().tenantId(),
                                SupportScope.SUPPORT_TENANT_READ,
                                "isolation-race",
                                "grant-race-check",
                                () -> "OK");
                        accessSuccesses.incrementAndGet();
                        return "ACCESS_OK";
                    } catch (CommerceOsException ex) {
                        accessDenied.incrementAndGet();
                        return "ACCESS_DENIED";
                    }
                },
                () -> {
                    suite.mockMvc()
                            .perform(post("/api/v1/platform/support-grants/" + s.kitroomGrantId() + "/revoke")
                                    .header("Origin", TenantIsolationSuite.PLATFORM_ORIGIN)
                                    .header("X-CSRF-Token", s.platformApprover().csrfToken())
                                    .cookie(s.platformApprover().sessionCookie())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"reason\":\"Race test revocation\"}"))
                            .andExpect(status().isOk());
                    return "REVOKED";
                });
        suite.runConcurrently(grantRaces, Duration.ofSeconds(15));
        assertThat(accessSuccesses.get() + accessDenied.get()).isEqualTo(1);

        // Post-revocation guard invocation must always fail closed.
        assertThatThrownBy(() -> supportGrantGuard.executeWithSupportGrant(
                        ops1Actor,
                        s.kitroomGrantId(),
                        s.kitroom().tenantId(),
                        SupportScope.SUPPORT_TENANT_READ,
                        "post-revoke",
                        "post-revoke-check",
                        () -> "OK"))
                .isInstanceOf(CommerceOsException.class);

        // Verify direct SupportGrantSummary duration upper bound & clean audit redaction.
        assertThatThrownBy(() -> suite.requestAndApproveSupportGrantDirect(
                        s.platformRequester().userId(),
                        s.platformApprover().userId(),
                        s.kitroom().tenantId(),
                        Set.of(SupportScope.SUPPORT_TENANT_READ),
                        61))
                .isInstanceOf(CommerceOsException.class);

        verifyNoSecretsInAuditTables(
                s.kitroom().tenantId(),
                s.loomcraft().tenantId(),
                s.kitroomOwner().totpSecret(),
                "KitOwner!2026A",
                "OpsRequester!2026P",
                s.kitroomShopper().sessionCookie().getValue());
    }

    private void verifyShopperSessionCrossStoreIdor(DualTenantScenario s) throws Exception {
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/auth/session")
                                .header("Origin", s.loomcraft().storefrontOrigin())
                                .cookie(s.kitroomShopper().sessionCookie()),
                        "GET",
                        "/api/v1/auth/session",
                        s.loomcraft().primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false))
                .andExpect(jsonPath("$.userId").doesNotExist());
    }

    private void verifyShopperVerifyTokenCrossStore(DualTenantScenario s) throws Exception {
        String newEmail = "pending.verify@commerceos.test";
        CsrfTokenBundle kitCsrf = suite.fetchCsrf(s.kitroom().storefrontOrigin(), s.kitroom());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/register")
                                .header("Origin", s.kitroom().storefrontOrigin())
                                .header("X-CSRF-Token", kitCsrf.token())
                                .cookie(kitCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of(
                                        "email",
                                        newEmail,
                                        "password",
                                        "VerifyPw!2026A",
                                        "displayName",
                                        "Verify Shopper"))),
                        "POST",
                        "/api/v1/auth/register",
                        s.kitroom().primaryHost()))
                .andExpect(status().isAccepted());
        String kitToken =
                suite.authEmails().lastFor(newEmail, s.kitroom().tenantId()).rawToken();
        CsrfTokenBundle loomCsrf = suite.fetchCsrf(s.loomcraft().storefrontOrigin(), s.loomcraft());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/verify-email")
                                .header("Origin", s.loomcraft().storefrontOrigin())
                                .header("X-CSRF-Token", loomCsrf.token())
                                .cookie(loomCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("token", kitToken))),
                        "POST",
                        "/api/v1/auth/verify-email",
                        s.loomcraft().primaryHost()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OR_EXPIRED_TOKEN"));
    }

    private void verifyShopperResetTokenCrossStore(DualTenantScenario s) throws Exception {
        CsrfTokenBundle kitCsrf = suite.fetchCsrf(s.kitroom().storefrontOrigin(), s.kitroom());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/password/reset-request")
                                .header("Origin", s.kitroom().storefrontOrigin())
                                .header("X-CSRF-Token", kitCsrf.token())
                                .cookie(kitCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("email", s.kitroomShopper().email()))),
                        "POST",
                        "/api/v1/auth/password/reset-request",
                        s.kitroom().primaryHost()))
                .andExpect(status().isAccepted());
        String kitResetToken = suite.authEmails()
                .lastFor(s.kitroomShopper().email(), s.kitroom().tenantId())
                .rawToken();
        CsrfTokenBundle loomCsrf = suite.fetchCsrf(s.loomcraft().storefrontOrigin(), s.loomcraft());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/password/reset")
                                .header("Origin", s.loomcraft().storefrontOrigin())
                                .header("X-CSRF-Token", loomCsrf.token())
                                .cookie(loomCsrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("token", kitResetToken, "newPassword", "CrossReset!2026B"))),
                        "POST",
                        "/api/v1/auth/password/reset",
                        s.loomcraft().primaryHost()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OR_EXPIRED_TOKEN"));
    }

    private void verifyShopperLogoutCrossStore(DualTenantScenario s) throws Exception {
        Cookie loomCookie = s.loomcraftShopper().sessionCookie();
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/logout")
                                .header("Origin", s.kitroom().storefrontOrigin())
                                .header("X-CSRF-Token", s.kitroomShopper().csrfToken())
                                .cookie(s.kitroomShopper().sessionCookie()),
                        "POST",
                        "/api/v1/auth/logout",
                        s.kitroom().primaryHost()))
                .andExpect(status().isNoContent());

        // Kitroom shopper session is invalidated by Kitroom logout, while Loomcraft shopper remains active.
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/auth/session")
                                .header("Origin", s.kitroom().storefrontOrigin())
                                .cookie(s.kitroomShopper().sessionCookie()),
                        "GET",
                        "/api/v1/auth/session",
                        s.kitroom().primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));

        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/auth/session")
                                .header("Origin", s.loomcraft().storefrontOrigin())
                                .cookie(loomCookie),
                        "GET",
                        "/api/v1/auth/session",
                        s.loomcraft().primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(
                        jsonPath("$.userId").value(s.loomcraftShopper().userId().toString()));
    }

    private void verifyStaffListCrossTenantDenied(DualTenantScenario s) throws Exception {
        suite.mockMvc()
                .perform(get("/api/v1/merchant/staff")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.kitroom().tenantId().toString())
                        .cookie(s.loomcraftOwner().sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));
    }

    private void verifyStaffRolePatchCrossTenantIdor(DualTenantScenario s) throws Exception {
        suite.stepUpMerchant(s.kitroomOwner());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/staff/" + s.sharedLoomcraftMembershipId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.kitroom().tenantId().toString())
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("systemRole", "CATALOG", "extraPermissions", List.of()))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    private void verifyStaffRevokeCrossTenantIdor(DualTenantScenario s) throws Exception {
        suite.stepUpMerchant(s.kitroomOwner());
        suite.mockMvc()
                .perform(delete("/api/v1/merchant/staff/" + s.sharedLoomcraftMembershipId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.kitroom().tenantId().toString())
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    private void verifyInviteListIsolation(DualTenantScenario s) throws Exception {
        suite.mockMvc()
                .perform(get("/api/v1/merchant/staff/invitations")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.loomcraft().tenantId().toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));
    }

    private void verifyInviteCreateLowPrivilegeTenantDenied(DualTenantScenario s) throws Exception {
        suite.stepUpMerchant(s.sharedMerchant());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/staff/invitations")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.loomcraft().tenantId().toString())
                        .header("X-CSRF-Token", s.sharedMerchant().csrfToken())
                        .cookie(s.sharedMerchant().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email", "escalate@commerceos.test",
                                "systemRole", "CATALOG",
                                "extraPermissions", List.of()))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    private void verifyInviteRevokeCrossTenantIdor(DualTenantScenario s, CreateInvitationResponse loomInvite)
            throws Exception {
        suite.stepUpMerchant(s.kitroomOwner());
        suite.mockMvc()
                .perform(delete("/api/v1/merchant/staff/invitations/" + loomInvite.invitationId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.kitroom().tenantId().toString())
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    private void verifyInviteAcceptConflictingHeader(DualTenantScenario s, CreateInvitationResponse kitInvite)
            throws Exception {
        MerchantSessionFixture pendingUser =
                suite.registerAndVerifyMerchant("pending.kit@commerceos.test", "PendKit!2026", "Pending");
        suite.mockMvc()
                .perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.loomcraft().tenantId().toString())
                        .header("X-CSRF-Token", pendingUser.csrfToken())
                        .cookie(pendingUser.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", kitInvite.rawToken()))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TENANT_SELECTION"));
    }

    private void verifySupportGrantCrossTenantDenied(DualTenantScenario s) {
        AuthenticatedActor opsActor = new AuthenticatedActor(
                s.platformRequester().userId(),
                AuthAudience.PLATFORM,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);
        assertThatThrownBy(() -> supportGrantGuard.executeWithSupportGrant(
                        opsActor,
                        s.kitroomGrantId(),
                        s.loomcraft().tenantId(),
                        SupportScope.SUPPORT_TENANT_READ,
                        "idor-cross-tenant",
                        "loomcraft:diag",
                        () -> "OK"))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.SUPPORT_GRANT_INVALID));
    }

    private void verifyAuditContextMismatchDenied(DualTenantScenario s) {
        assertThatThrownBy(() -> suite.executeInTrustedTenantTx(s.kitroom().tenantId(), () -> {
                    auditRecorder.recordTenant(new TenantAuditEntry(
                            s.loomcraft().tenantId(),
                            s.kitroomOwner().userId().toString(),
                            ActorType.MERCHANT_USER,
                            null,
                            "FORGED_CROSS_AUDIT",
                            "resource:x",
                            AuditResult.DENIED,
                            Map.of(),
                            clock.instant(),
                            null));
                    return null;
                }))
                .isInstanceOf(Exception.class);
    }

    private void verifyOutboxClaimCrossTenantTamperRejected(DualTenantScenario s) {
        suite.executeInTrustedTenantTx(
                s.kitroom().tenantId(),
                () -> outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                        s.kitroom().tenantId(),
                        null,
                        "Order",
                        "ord-kit-1",
                        1L,
                        "test.idor.event",
                        1,
                        Map.of("tenant", "kitroom"),
                        null,
                        null)));
        List<OutboxClaim> claims =
                outboxCoordinator.claimTenantBatch(s.kitroom().tenantId(), "worker-kit", 10, Duration.ofSeconds(30));
        assertThat(claims).hasSize(1);
        OutboxClaim kitClaim = claims.getFirst();
        OutboxClaim forgedForLoomcraft = new OutboxClaim(
                kitClaim.id(),
                OutboxScope.TENANT,
                s.loomcraft().tenantId(),
                kitClaim.eventId(),
                kitClaim.aggregateType(),
                kitClaim.aggregateId(),
                kitClaim.aggregateVersion(),
                kitClaim.eventType(),
                kitClaim.schemaVersion(),
                kitClaim.safePayloadJson(),
                kitClaim.attempts(),
                kitClaim.maxAttempts(),
                kitClaim.claimToken(),
                kitClaim.leaseUntil());
        assertThat(outboxCoordinator.completePublished(forgedForLoomcraft)).isFalse();
    }

    private UUID lookupMembershipId(UUID tenantId, UUID merchantUserId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> rbacRepository
                        .findMembershipByUserAndTenant(tenantId, merchantUserId)
                        .orElseThrow()
                        .id());
    }

    private int countActiveOwners(UUID tenantId) {
        return suite.executeInTrustedTenantTx(tenantId, () -> rbacRepository.countActiveOwners(tenantId));
    }

    private void verifyNoSecretsInAuditTables(UUID kitroomId, UUID loomcraftId, String... forbiddenSecrets) {
        for (UUID tenantId : List.of(kitroomId, loomcraftId)) {
            List<String> tenantDiffs = suite.executeInTrustedTenantTx(
                    tenantId,
                    () -> jdbcClient
                            .sql("SELECT safe_diff::text FROM public.audit_logs")
                            .query(String.class)
                            .list());
            assertThat(tenantDiffs).isNotEmpty();
            for (String diff : tenantDiffs) {
                suite.assertNoSensitiveMaterial(diff, forbiddenSecrets);
            }
        }
        List<String> platformDiffs = jdbcClient
                .sql("SELECT safe_diff::text FROM public.platform_audit_logs")
                .query(String.class)
                .list();
        assertThat(platformDiffs).isNotEmpty();
        for (String diff : platformDiffs) {
            suite.assertNoSensitiveMaterial(diff, forbiddenSecrets);
        }
    }
}
