package com.commerceos.isolation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.application.PlatformAdminProvisioner;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.isolation.IsolationTestSupport.CapturingAuthEmailBus;
import com.commerceos.isolation.IsolationTestSupport.CapturingInvitationEmailBus;
import com.commerceos.isolation.IsolationTestSupport.MutableIsolationClock;
import com.commerceos.platformops.application.SupportGrantModels.CreateSupportGrantRequest;
import com.commerceos.platformops.application.SupportGrantModels.SupportGrantSummary;
import com.commerceos.platformops.application.SupportGrantService;
import com.commerceos.platformops.application.SupportScope;
import com.commerceos.platformops.internal.entitlement.EntitlementCacheService;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.notification.StaffInvitationEmailPort.StaffInvitationEmail;
import com.commerceos.tenancy.internal.persistence.RbacJdbcRepository;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reusable Phase 2D+ adversarial tenant-isolation harness providing composition-friendly fixtures
 * for dual tenants (Kitroom and Loomcraft), isolated shopper/merchant/platform identities,
 * signed storefront ingress requests, {@code app_runtime} native SQL execution, concurrency barriers,
 * database state snapshots, and Redis key inspection without introducing production test bypasses.
 */
public final class TenantIsolationSuite {

    public static final String MERCHANT_ORIGIN = "https://merchant.commerceos.test";
    public static final String PLATFORM_ORIGIN = "https://platform.commerceos.test";
    private static final String BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    private final WebApplicationContext webContext;
    private final JsonMapper jsonMapper;
    private final StringRedisTemplate redisTemplate;
    private final TenantProvisioningService provisioningService;
    private final PlatformAdminProvisioner platformAdminProvisioner;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final SupportGrantService supportGrantService;
    private final RbacJdbcRepository rbacRepository;
    private final TenancyProperties tenancyProperties;
    private final MutableIsolationClock clock;
    private final CapturingAuthEmailBus authEmails;
    private final CapturingInvitationEmailBus invitationEmails;
    private final AtomicInteger stubOrderSeq = new AtomicInteger(90_000);
    private volatile MockMvc mockMvc;

    public TenantIsolationSuite(
            WebApplicationContext webContext,
            JsonMapper jsonMapper,
            StringRedisTemplate redisTemplate,
            TenantProvisioningService provisioningService,
            PlatformAdminProvisioner platformAdminProvisioner,
            TenantTransactionExecutor tenantTxExecutor,
            SupportGrantService supportGrantService,
            RbacJdbcRepository rbacRepository,
            TenancyProperties tenancyProperties,
            MutableIsolationClock clock,
            CapturingAuthEmailBus authEmails,
            CapturingInvitationEmailBus invitationEmails) {
        this.webContext = Objects.requireNonNull(webContext, "webContext must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.provisioningService = Objects.requireNonNull(provisioningService, "provisioningService must not be null");
        this.platformAdminProvisioner =
                Objects.requireNonNull(platformAdminProvisioner, "platformAdminProvisioner must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.supportGrantService = Objects.requireNonNull(supportGrantService, "supportGrantService must not be null");
        this.rbacRepository = Objects.requireNonNull(rbacRepository, "rbacRepository must not be null");
        this.tenancyProperties = Objects.requireNonNull(tenancyProperties, "tenancyProperties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.authEmails = Objects.requireNonNull(authEmails, "authEmails must not be null");
        this.invitationEmails = Objects.requireNonNull(invitationEmails, "invitationEmails must not be null");
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {
        @Bean
        public TenantIsolationSuite tenantIsolationSuite(
                WebApplicationContext webContext,
                JsonMapper jsonMapper,
                StringRedisTemplate redisTemplate,
                TenantProvisioningService provisioningService,
                PlatformAdminProvisioner platformAdminProvisioner,
                TenantTransactionExecutor tenantTxExecutor,
                SupportGrantService supportGrantService,
                RbacJdbcRepository rbacRepository,
                TenancyProperties tenancyProperties,
                MutableIsolationClock clock,
                CapturingAuthEmailBus authEmails,
                CapturingInvitationEmailBus invitationEmails) {
            return new TenantIsolationSuite(
                    webContext,
                    jsonMapper,
                    redisTemplate,
                    provisioningService,
                    platformAdminProvisioner,
                    tenantTxExecutor,
                    supportGrantService,
                    rbacRepository,
                    tenancyProperties,
                    clock,
                    authEmails,
                    invitationEmails);
        }
    }

    public MockMvc mockMvc() {
        if (mockMvc == null) {
            mockMvc = MockMvcBuilders.webAppContextSetup(webContext)
                    .apply(springSecurity())
                    .build();
        }
        return mockMvc;
    }

    public void resetTransientHarnessState() {
        resetTransientHarnessState(IsolationTestSupport.currentTestSecond());
    }

    public void resetTransientHarnessState(Instant fixedNow) {
        clock.setInstant(fixedNow);
        authEmails.clear();
        invitationEmails.clear();
        clearRedisRateLimitKeys();
    }

    public void clearRedisRateLimitKeys() {
        Set<String> keys = redisTemplate.keys("cos:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    public Set<String> listRedisRateLimitKeys() {
        Set<String> keys = redisTemplate.keys("cos:rl:*");
        return keys == null ? Set.of() : Set.copyOf(keys);
    }

    public MutableIsolationClock clock() {
        return clock;
    }

    public CapturingAuthEmailBus authEmails() {
        return authEmails;
    }

    public CapturingInvitationEmailBus invitationEmails() {
        return invitationEmails;
    }

    public StoreFixture provisionPublishedStore(String slug, String storeName, UUID ownerMerchantUserId) {
        ProvisionTenantResult provisioned = provisioningService.provisionTenantWithOwner(
                new ProvisionTenantCommand(
                        "prov-" + slug + "-" + UUID.randomUUID(), slug, storeName, "Asia/Kolkata", null, storeName),
                ownerMerchantUserId);
        provisioningService.publishStorefront(provisioned.tenantId(), "platform:isolation-suite");
        return new StoreFixture(
                provisioned.tenantId(),
                provisioned.slug(),
                storeName,
                provisioned.primaryHost(),
                "https://" + provisioned.primaryHost());
    }

    private void assignProPlanToIsolationStore(UUID tenantId) {
        JdbcClient jdbcClient = webContext.getBean(JdbcClient.class);
        UUID proPlanId = UUID.fromString("a1000000-0000-0000-0000-000000000003");
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.subscriptions
                            SET plan_id = :proPlanId,
                                plan_code_snapshot = 'PRO',
                                unit_price_paise = 299900,
                                version = version + 1,
                                updated_at = :now
                            WHERE tenant_id = :tenantId
                            """)
                    .param("proPlanId", proPlanId)
                    .param("tenantId", tenantId)
                    .param("now", java.time.OffsetDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC))
                    .update();
            return null;
        });
        webContext
                .getBeanProvider(EntitlementCacheService.class)
                .ifAvailable(cache -> cache.invalidateTenant(tenantId));
    }

    public DualTenantScenario provisionDualTenantScenario(String sharedShopperEmail) throws Exception {
        MerchantSessionFixture kitroomOwner = enrollMfa(
                registerAndVerifyMerchant("kitroom.owner@commerceos.test", "KitOwner!2026A", "Kitroom Owner"));
        MerchantSessionFixture loomcraftOwner = enrollMfa(
                registerAndVerifyMerchant("loomcraft.owner@commerceos.test", "LoomOwner!2026B", "Loomcraft Owner"));
        MerchantSessionFixture sharedMerchant = enrollMfa(
                registerAndVerifyMerchant("shared.staff@commerceos.test", "SharedStaff!2026C", "Shared Merchant"));
        MerchantSessionFixture kitroomSupport =
                registerAndVerifyMerchant("kitroom.support@commerceos.test", "KitSupport!2026D", "Kitroom Support");

        StoreFixture kitroom = provisionPublishedStore("kitroom", "Kitroom", kitroomOwner.userId());
        StoreFixture loomcraft = provisionPublishedStore("loomcraft", "Loomcraft", loomcraftOwner.userId());
        // Dual-tenant suites add 3+ staff seats, coupons, and extended analytics fixtures across stores,
        // so promote these multi-actor harness stores from STARTER trial (2 seats) to PRO baseline.
        assignProPlanToIsolationStore(kitroom.tenantId());
        assignProPlanToIsolationStore(loomcraft.tenantId());

        UUID kitSharedMembershipId = inviteAndAccept(
                kitroomOwner, kitroom.tenantId(), sharedMerchant.email(), SystemRole.OWNER, List.of(), sharedMerchant);
        UUID kitSupportMembershipId = inviteAndAccept(
                kitroomOwner,
                kitroom.tenantId(),
                kitroomSupport.email(),
                SystemRole.FULFILMENT,
                List.of(),
                kitroomSupport);
        UUID loomSharedMembershipId = inviteAndAccept(
                loomcraftOwner,
                loomcraft.tenantId(),
                sharedMerchant.email(),
                SystemRole.CATALOG,
                List.of(),
                sharedMerchant);

        ShopperSessionFixture kitShopper =
                registerAndVerifyShopper(kitroom, sharedShopperEmail, "KitShopper!2026X", "Kit Shopper");
        ShopperSessionFixture loomShopper =
                registerAndVerifyShopper(loomcraft, sharedShopperEmail, "LoomShopper!2026Y", "Loom Shopper");

        PlatformSessionFixture requester =
                provisionPlatformOperator("ops.req@commerceos.test", "OpsRequester!2026P", "Ops Requester");
        PlatformSessionFixture approver =
                provisionPlatformOperator("ops.app@commerceos.test", "OpsApprover!2026Q", "Ops Approver");

        UUID kitGrantId = requestAndApproveSupportGrant(
                requester, approver, kitroom.tenantId(), List.of(SupportScope.SUPPORT_TENANT_READ), 30, "INC-ISO-1");

        return new DualTenantScenario(
                kitroom,
                loomcraft,
                kitroomOwner,
                loomcraftOwner,
                sharedMerchant,
                kitroomSupport,
                kitSharedMembershipId,
                kitSupportMembershipId,
                loomSharedMembershipId,
                kitShopper,
                loomShopper,
                requester,
                approver,
                kitGrantId);
    }

    public CsrfTokenBundle fetchCsrf(String origin, StoreFixture optionalStore) throws Exception {
        MockHttpServletRequestBuilder req = get("/api/v1/auth/csrf").header("Origin", origin);
        if (optionalStore != null) {
            applySignedInternalHeaders(req, "GET", "/api/v1/auth/csrf", optionalStore.primaryHost());
        }
        MvcResult result = mockMvc().perform(req).andExpect(status().isOk()).andReturn();
        JsonNode json = jsonMapper.readTree(result.getResponse().getContentAsString());
        Cookie[] cookies = result.getResponse().getCookies();
        Cookie csrfCookie = (cookies != null && cookies.length > 0) ? cookies[0] : null;
        return new CsrfTokenBundle(json.path("csrfToken").asString(), csrfCookie);
    }

    public MerchantSessionFixture registerAndVerifyMerchant(String email, String password, String displayName)
            throws Exception {
        CsrfTokenBundle csrf = fetchCsrf(MERCHANT_ORIGIN, null);
        mockMvc()
                .perform(post("/api/v1/auth/register")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", email, "password", password, "displayName", displayName))))
                .andExpect(status().isAccepted());
        AuthEmailDeliveryPort.AuthEmailMessage emailMsg = authEmails.lastFor(email, null);
        mockMvc()
                .perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", emailMsg.rawToken()))))
                .andExpect(status().isOk());
        return loginMerchant(email, password);
    }

    public MerchantSessionFixture loginMerchant(String email, String password) throws Exception {
        LoginResponseBundle login = executeLogin(MERCHANT_ORIGIN, null, "__Host-cos_merchant", email, password);
        return new MerchantSessionFixture(
                UUID.fromString(login.body().path("userId").asString()),
                email,
                login.sessionCookie(),
                login.csrfToken(),
                login.body().path("authState").asString(),
                null,
                List.of());
    }

    public MerchantSessionFixture enrollMfa(MerchantSessionFixture merchant) throws Exception {
        EnrolledMfa mfa = performMfaEnrollment(
                MERCHANT_ORIGIN, merchant.sessionCookie(), merchant.csrfToken(), "__Host-cos_merchant");
        MerchantSessionFixture updated = new MerchantSessionFixture(
                merchant.userId(),
                merchant.email(),
                mfa.sessionCookie(),
                mfa.csrfToken(),
                AuthSessionState.AUTHENTICATED.name(),
                mfa.totpSecret(),
                mfa.recoveryCodes());
        return stepUpMerchant(updated);
    }

    public MerchantSessionFixture completeMerchantMfaChallenge(MerchantSessionFixture challenged, String totpSecret)
            throws Exception {
        String code = generateTotpCode(totpSecret, clock.instant());
        MvcResult res = mockMvc()
                .perform(post("/api/v1/auth/mfa/verify")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", challenged.csrfToken())
                        .cookie(challenged.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return new MerchantSessionFixture(
                challenged.userId(),
                challenged.email(),
                res.getResponse().getCookie("__Host-cos_merchant"),
                json.path("csrfToken").asString(),
                json.path("authState").asString(),
                totpSecret,
                challenged.recoveryCodes());
    }

    public MerchantSessionFixture stepUpMerchant(MerchantSessionFixture merchant) throws Exception {
        clock.advance(Duration.ofSeconds(31));
        String code = generateTotpCode(merchant.totpSecret(), clock.instant());
        MvcResult res = mockMvc()
                .perform(post("/api/v1/auth/mfa/step-up")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", merchant.csrfToken())
                        .cookie(merchant.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
                .andExpect(status().isOk())
                .andReturn();
        Cookie rotatedCookie = res.getResponse().getCookie("__Host-cos_merchant");
        String rotatedCsrf = jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("csrfToken")
                .asString();
        merchant.rotateSession(rotatedCookie, rotatedCsrf);
        return merchant;
    }

    public ShopperSessionFixture registerAndVerifyShopper(
            StoreFixture store, String email, String password, String displayName) throws Exception {
        CsrfTokenBundle csrf = fetchCsrf(store.storefrontOrigin(), store);
        mockMvc()
                .perform(applySignedInternalHeaders(
                        post("/api/v1/auth/register")
                                .header("Origin", store.storefrontOrigin())
                                .header("X-CSRF-Token", csrf.token())
                                .cookie(csrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("email", email, "password", password, "displayName", displayName))),
                        "POST",
                        "/api/v1/auth/register",
                        store.primaryHost()))
                .andExpect(status().isAccepted());
        AuthEmailDeliveryPort.AuthEmailMessage emailMsg = authEmails.lastFor(email, store.tenantId());
        mockMvc()
                .perform(applySignedInternalHeaders(
                        post("/api/v1/auth/verify-email")
                                .header("Origin", store.storefrontOrigin())
                                .header("X-CSRF-Token", csrf.token())
                                .cookie(csrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("token", emailMsg.rawToken()))),
                        "POST",
                        "/api/v1/auth/verify-email",
                        store.primaryHost()))
                .andExpect(status().isOk());
        return loginShopper(store, email, password);
    }

    public ShopperSessionFixture loginShopper(StoreFixture store, String email, String password) throws Exception {
        LoginResponseBundle login =
                executeLogin(store.storefrontOrigin(), store, "__Host-cos_shopper", email, password);
        return new ShopperSessionFixture(
                store.tenantId(),
                UUID.fromString(login.body().path("userId").asString()),
                email,
                login.sessionCookie(),
                login.csrfToken());
    }

    public PlatformSessionFixture provisionPlatformOperator(String email, String password, String displayName)
            throws Exception {
        UUID userId = platformAdminProvisioner.provisionPlatformAdmin(email, password, displayName);
        LoginResponseBundle login = executeLogin(PLATFORM_ORIGIN, null, "__Host-cos_platform", email, password);
        EnrolledMfa mfa =
                performMfaEnrollment(PLATFORM_ORIGIN, login.sessionCookie(), login.csrfToken(), "__Host-cos_platform");
        return new PlatformSessionFixture(
                userId, email, mfa.sessionCookie(), mfa.csrfToken(), mfa.totpSecret(), mfa.recoveryCodes());
    }

    public PlatformSessionFixture stepUpPlatform(PlatformSessionFixture operator) throws Exception {
        clock.advance(Duration.ofSeconds(31));
        String code = generateTotpCode(operator.totpSecret(), clock.instant());
        MvcResult res = mockMvc()
                .perform(post("/api/v1/auth/mfa/step-up")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", operator.csrfToken())
                        .cookie(operator.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
                .andExpect(status().isOk())
                .andReturn();
        Cookie rotatedCookie = res.getResponse().getCookie("__Host-cos_platform");
        String rotatedCsrf = jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("csrfToken")
                .asString();
        operator.rotateSession(rotatedCookie, rotatedCsrf);
        return operator;
    }

    public UUID inviteAndAccept(
            MerchantSessionFixture inviterOwner,
            UUID tenantId,
            String recipientEmail,
            SystemRole role,
            List<String> extraPermissions,
            MerchantSessionFixture recipientSession)
            throws Exception {
        CreateInvitationResponse created =
                createInvitation(inviterOwner, tenantId, recipientEmail, role, extraPermissions);
        MvcResult acceptRes = mockMvc()
                .perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", recipientSession.csrfToken())
                        .cookie(recipientSession.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", created.rawToken()))))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(acceptRes.getResponse().getContentAsString())
                .path("membershipId")
                .asString());
    }

    public CreateInvitationResponse createInvitation(
            MerchantSessionFixture owner,
            UUID tenantId,
            String recipientEmail,
            SystemRole role,
            List<String> extraPermissions)
            throws Exception {
        stepUpMerchant(owner);
        MvcResult res = mockMvc()
                .perform(post("/api/v1/merchant/staff/invitations")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email", recipientEmail,
                                "systemRole", role.name(),
                                "extraPermissions", extraPermissions))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        UUID invitationId = UUID.fromString(json.path("invitationId").asString());
        StaffInvitationEmail sent = invitationEmails.lastFor(recipientEmail);
        return new CreateInvitationResponse(invitationId, sent.rawToken(), sent.actionUrl());
    }

    public UUID requestAndApproveSupportGrant(
            PlatformSessionFixture requester,
            PlatformSessionFixture approver,
            UUID targetTenantId,
            List<SupportScope> scopes,
            int durationMinutes,
            String ticketReference)
            throws Exception {
        stepUpPlatform(requester);
        MvcResult created = mockMvc()
                .perform(post("/api/v1/platform/support-grants")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", requester.csrfToken())
                        .cookie(requester.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "operatorId",
                                requester.userId().toString(),
                                "targetTenantId",
                                targetTenantId.toString(),
                                "ticketRef",
                                ticketReference,
                                "reason",
                                "Authorized support verification",
                                "scopes",
                                scopes.stream().map(Enum::name).toList(),
                                "durationMinutes",
                                durationMinutes))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID grantId = UUID.fromString(jsonMapper
                .readTree(created.getResponse().getContentAsString())
                .path("grantId")
                .asString());
        stepUpPlatform(approver);
        mockMvc()
                .perform(post("/api/v1/platform/support-grants/" + grantId + "/approve")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", approver.csrfToken())
                        .cookie(approver.sessionCookie()))
                .andExpect(status().isOk());
        return grantId;
    }

    public SupportGrantSummary requestAndApproveSupportGrantDirect(
            UUID requesterUserId,
            UUID approverUserId,
            UUID targetTenantId,
            Set<SupportScope> scopes,
            int durationMinutes) {
        AuthenticatedActor reqActor = new AuthenticatedActor(
                requesterUserId,
                AuthAudience.PLATFORM,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);
        SupportGrantSummary created = supportGrantService.requestSupportGrant(
                reqActor,
                new CreateSupportGrantRequest(
                        requesterUserId,
                        targetTenantId,
                        "INC-DIRECT-1",
                        "Direct support grant verification",
                        scopes.stream().map(Enum::name).toList(),
                        durationMinutes));
        AuthenticatedActor appActor = new AuthenticatedActor(
                approverUserId,
                AuthAudience.PLATFORM,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);
        return supportGrantService.approveSupportGrant(appActor, created.grantId());
    }

    public MockHttpServletRequestBuilder applySignedInternalHeaders(
            MockHttpServletRequestBuilder builder, String method, String path, String host) {
        long ts = clock.instant().getEpochSecond();
        String sig =
                InternalHostSignatureVerifier.signHex(tenancyProperties.internalHmacSecret(), method, path, ts, host);
        return builder.header(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, host)
                .header(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts))
                .header(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig);
    }

    public MockHttpServletRequestBuilder signedStorefrontPost(
            StoreFixture store, String path, ShopperSessionFixture optionalSession, Object body) throws Exception {
        MockHttpServletRequestBuilder req = MockMvcRequestBuilders.post(path)
                .header("Origin", store.storefrontOrigin())
                .contentType(MediaType.APPLICATION_JSON);
        if (optionalSession != null) {
            req.header("X-CSRF-Token", optionalSession.csrfToken()).cookie(optionalSession.sessionCookie());
        }
        if (body != null) {
            req.content(jsonMapper.writeValueAsString(body));
        }
        return applySignedInternalHeaders(req, "POST", path, store.primaryHost());
    }

    public <T> T executeInTrustedTenantTx(UUID tenantId, Supplier<T> action) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, action);
    }

    public <T> T executeInNewTrustedTenantTx(UUID tenantId, Supplier<T> action) {
        return tenantTxExecutor.executeInNewTenantTransaction(tenantId, action);
    }

    public <T> T executeAsAppRuntime(
            String jdbcUrl, String runtimePassword, UUID optionalTenantId, RuntimeSqlCallback<T> callback)
            throws Exception {
        try (Connection conn =
                DriverManager.getConnection(jdbcUrl, IsolationTestSupport.RUNTIME_USER, runtimePassword)) {
            conn.setAutoCommit(false);
            try {
                if (optionalTenantId != null) {
                    try (PreparedStatement ps = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                        ps.setString(1, optionalTenantId.toString());
                        ps.execute();
                    }
                }
                T result = callback.apply(conn);
                conn.commit();
                return result;
            } catch (Exception ex) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    public int queryBackendPid(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT pg_backend_pid()")) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    public TenantDbSnapshot snapshotTenantState(String jdbcUrl, String migrationPassword, UUID tenantId)
            throws Exception {
        try (Connection conn =
                DriverManager.getConnection(jdbcUrl, IsolationTestSupport.MIGRATION_USER, migrationPassword)) {
            int membershipCount =
                    queryCount(conn, "SELECT count(*) FROM public.memberships WHERE tenant_id = ?", tenantId);
            long membershipVersionSum = queryLong(
                    conn, "SELECT COALESCE(sum(version), 0) FROM public.memberships WHERE tenant_id = ?", tenantId);
            int activeMemberships = queryCount(
                    conn,
                    "SELECT count(*) FROM public.memberships WHERE tenant_id = ? AND status = 'ACTIVE'",
                    tenantId);
            int invitationCount =
                    queryCount(conn, "SELECT count(*) FROM public.staff_invitations WHERE tenant_id = ?", tenantId);
            int pendingInvitations = queryCount(
                    conn,
                    "SELECT count(*) FROM public.staff_invitations WHERE tenant_id = ? AND status = 'PENDING'",
                    tenantId);
            int outboxCount =
                    queryCount(conn, "SELECT count(*) FROM public.outbox_events WHERE tenant_id = ?", tenantId);
            int shopperIdentities =
                    queryCount(conn, "SELECT count(*) FROM public.shopper_identities WHERE tenant_id = ?", tenantId);
            int activeShopperSessions = queryCount(
                    conn,
                    "SELECT count(*) FROM public.shopper_sessions WHERE tenant_id = ? AND revoked_at IS NULL",
                    tenantId);
            int auditCount = queryCount(conn, "SELECT count(*) FROM public.audit_logs WHERE tenant_id = ?", tenantId);
            return new TenantDbSnapshot(
                    tenantId,
                    membershipCount,
                    membershipVersionSum,
                    activeMemberships,
                    invitationCount,
                    pendingInvitations,
                    outboxCount,
                    shopperIdentities,
                    activeShopperSessions,
                    auditCount);
        }
    }

    public void assertCoreEntityStateUnchanged(TenantDbSnapshot before, TenantDbSnapshot after) {
        assertThat(after.tenantId()).isEqualTo(before.tenantId());
        assertThat(after.membershipCount()).isEqualTo(before.membershipCount());
        assertThat(after.membershipVersionSum()).isEqualTo(before.membershipVersionSum());
        assertThat(after.activeMemberships()).isEqualTo(before.activeMemberships());
        assertThat(after.invitationCount()).isEqualTo(before.invitationCount());
        assertThat(after.pendingInvitations()).isEqualTo(before.pendingInvitations());
        assertThat(after.outboxCount()).isEqualTo(before.outboxCount());
        assertThat(after.shopperIdentities()).isEqualTo(before.shopperIdentities());
        assertThat(after.activeShopperSessions()).isEqualTo(before.activeShopperSessions());
    }

    public CatalogTenantDbSnapshot snapshotCatalogTenantState(String jdbcUrl, String migrationPassword, UUID tenantId)
            throws Exception {
        try (Connection conn =
                DriverManager.getConnection(jdbcUrl, IsolationTestSupport.MIGRATION_USER, migrationPassword)) {
            int productCount = queryCount(conn, "SELECT count(*) FROM public.products WHERE tenant_id = ?", tenantId);
            long productVersionSum = queryLong(
                    conn, "SELECT COALESCE(sum(version), 0) FROM public.products WHERE tenant_id = ?", tenantId);
            int sizeGuideCount =
                    queryCount(conn, "SELECT count(*) FROM public.size_guides WHERE tenant_id = ?", tenantId);
            long sizeGuideVersionSum = queryLong(
                    conn, "SELECT COALESCE(sum(version), 0) FROM public.size_guides WHERE tenant_id = ?", tenantId);
            int attributeCount =
                    queryCount(conn, "SELECT count(*) FROM public.attributes WHERE tenant_id = ?", tenantId);
            int variantCount =
                    queryCount(conn, "SELECT count(*) FROM public.product_variants WHERE tenant_id = ?", tenantId);
            long variantVersionSum = queryLong(
                    conn,
                    "SELECT COALESCE(sum(version), 0) FROM public.product_variants WHERE tenant_id = ?",
                    tenantId);
            int imageCount =
                    queryCount(conn, "SELECT count(*) FROM public.product_images WHERE tenant_id = ?", tenantId);
            long imageVersionSum = queryLong(
                    conn, "SELECT COALESCE(sum(version), 0) FROM public.product_images WHERE tenant_id = ?", tenantId);
            int categoryCount =
                    queryCount(conn, "SELECT count(*) FROM public.categories WHERE tenant_id = ?", tenantId);
            long categoryVersionSum = queryLong(
                    conn, "SELECT COALESCE(sum(version), 0) FROM public.categories WHERE tenant_id = ?", tenantId);
            int collectionCount =
                    queryCount(conn, "SELECT count(*) FROM public.collections WHERE tenant_id = ?", tenantId);
            long collectionVersionSum = queryLong(
                    conn, "SELECT COALESCE(sum(version), 0) FROM public.collections WHERE tenant_id = ?", tenantId);
            int addonCount =
                    queryCount(conn, "SELECT count(*) FROM public.addon_definitions WHERE tenant_id = ?", tenantId);
            long addonVersionSum = queryLong(
                    conn,
                    "SELECT COALESCE(sum(version), 0) FROM public.addon_definitions WHERE tenant_id = ?",
                    tenantId);
            int productAddonCount =
                    queryCount(conn, "SELECT count(*) FROM public.product_addons WHERE tenant_id = ?", tenantId);
            int themeCount = queryCount(conn, "SELECT count(*) FROM public.themes WHERE tenant_id = ?", tenantId);
            int pageCount = queryCount(conn, "SELECT count(*) FROM public.pages WHERE tenant_id = ?", tenantId);
            int auditCount = queryCount(conn, "SELECT count(*) FROM public.audit_logs WHERE tenant_id = ?", tenantId);
            return new CatalogTenantDbSnapshot(
                    tenantId,
                    productCount,
                    productVersionSum,
                    sizeGuideCount,
                    sizeGuideVersionSum,
                    attributeCount,
                    variantCount,
                    variantVersionSum,
                    imageCount,
                    imageVersionSum,
                    categoryCount,
                    categoryVersionSum,
                    collectionCount,
                    collectionVersionSum,
                    addonCount,
                    addonVersionSum,
                    productAddonCount,
                    themeCount,
                    pageCount,
                    auditCount);
        }
    }

    public void assertCatalogEntityStateUnchanged(CatalogTenantDbSnapshot before, CatalogTenantDbSnapshot after) {
        assertThat(after.tenantId()).isEqualTo(before.tenantId());
        assertThat(after.productCount()).isEqualTo(before.productCount());
        assertThat(after.productVersionSum()).isEqualTo(before.productVersionSum());
        assertThat(after.sizeGuideCount()).isEqualTo(before.sizeGuideCount());
        assertThat(after.sizeGuideVersionSum()).isEqualTo(before.sizeGuideVersionSum());
        assertThat(after.attributeCount()).isEqualTo(before.attributeCount());
        assertThat(after.variantCount()).isEqualTo(before.variantCount());
        assertThat(after.variantVersionSum()).isEqualTo(before.variantVersionSum());
        assertThat(after.imageCount()).isEqualTo(before.imageCount());
        assertThat(after.imageVersionSum()).isEqualTo(before.imageVersionSum());
        assertThat(after.categoryCount()).isEqualTo(before.categoryCount());
        assertThat(after.categoryVersionSum()).isEqualTo(before.categoryVersionSum());
        assertThat(after.collectionCount()).isEqualTo(before.collectionCount());
        assertThat(after.collectionVersionSum()).isEqualTo(before.collectionVersionSum());
        assertThat(after.addonCount()).isEqualTo(before.addonCount());
        assertThat(after.addonVersionSum()).isEqualTo(before.addonVersionSum());
        assertThat(after.productAddonCount()).isEqualTo(before.productAddonCount());
        assertThat(after.themeCount()).isEqualTo(before.themeCount());
        assertThat(after.pageCount()).isEqualTo(before.pageCount());
    }

    public UUID createStubOrder(UUID tenantId) {
        UUID orderId = UUID.randomUUID();
        String displayNumber = "ORD-2026-" + stubOrderSeq.incrementAndGet();
        JdbcClient jdbc = webContext.getBean(JdbcClient.class);
        tenantTxExecutor.executeInNewTenantTransaction(tenantId, () -> {
            jdbc.sql("""
                    INSERT INTO public.orders (
                        id, tenant_id, display_number, customer_id, quote_id, cart_id,
                        payment_method, contact_snapshot, address_snapshot, policy_snapshot, currency,
                        subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                        cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                        tax_paise, grand_total_paise, status, version, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :num, NULL, NULL, NULL,
                        'PREPAID', '{"recipientName":"Test Stub"}'::jsonb,
                        '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR',
                        10000, 0, 0, 0, 0, 10000, 600, 600, 0, 0, 1200, 11200,
                        'PENDING_PAYMENT', 1, now(), now()
                    )
                    """)
                    .param("id", orderId)
                    .param("tid", tenantId)
                    .param("num", displayNumber)
                    .update();
            return null;
        });
        return orderId;
    }

    public UUID createStubOrderItem(UUID tenantId, UUID orderId, UUID productId, UUID variantId) {
        UUID itemId = UUID.randomUUID();
        JdbcClient jdbc = webContext.getBean(JdbcClient.class);
        tenantTxExecutor.executeInNewTenantTransaction(tenantId, () -> {
            jdbc.sql("""
                    INSERT INTO public.order_items (
                        id, tenant_id, order_id, product_id, variant_id, cart_line_id,
                        product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot,
                        options_snapshot, hsn_code, tax_class, gst_rate_bps, cod_allowed_snapshot,
                        ordered_qty, unit_price_paise, addon_unit_total_paise, configured_unit_price_paise,
                        addon_total_paise, line_subtotal_paise, discount_paise, taxable_paise,
                        cgst_paise, sgst_paise, utgst_paise, igst_paise, shipping_paise, line_total_paise,
                        has_addons, created_at
                    ) VALUES (
                        :id, :tid, :oid, :pid, :vid, 'stub-line',
                        'stub-slug', 'STUB-SKU', 'Stub Item', 'DEFAULT',
                        '{}'::jsonb, '6109', 'STANDARD', 1200, false,
                        1, 10000, 0, 10000, 0, 10000, 0, 10000, 600, 600, 0, 0, 0, 11200, false, now()
                    )
                    """)
                    .param("id", itemId)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("pid", productId)
                    .param("vid", variantId)
                    .update();
            return null;
        });
        return itemId;
    }

    public <T> List<T> runConcurrently(List<Callable<T>> tasks, Duration timeout) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch ready = new CountDownLatch(tasks.size());
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>(tasks.size());
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(timeout.toMillis(), TimeUnit.MILLISECONDS))
                            .isTrue();
                    return task.call();
                }));
            }
            assertThat(ready.await(timeout.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            start.countDown();
            List<T> results = new ArrayList<>(tasks.size());
            for (Future<T> future : futures) {
                results.add(future.get(timeout.toMillis(), TimeUnit.MILLISECONDS));
            }
            return List.copyOf(results);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    public List<SchemaRlsRow> discoverAndVerifyAllTenantRlsTables(Connection migConn) throws SQLException {
        String sql = """
                SELECT c.relname AS table_name,
                       c.relrowsecurity AS rls_enabled,
                       c.relforcerowsecurity AS force_rls,
                       r.rolname AS table_owner
                FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                JOIN pg_roles r ON r.oid = c.relowner
                WHERE n.nspname = 'public'
                  AND c.relkind = 'r'
                  AND c.relname <> 'flyway_schema_history'
                  AND (c.relrowsecurity OR c.relforcerowsecurity OR EXISTS (
                      SELECT 1
                      FROM information_schema.columns col
                      WHERE col.table_schema = 'public'
                        AND col.table_name = c.relname
                        AND col.column_name = 'tenant_id'
                  ))
                ORDER BY c.relname
                """;
        List<SchemaRlsRow> rows = new ArrayList<>();
        try (PreparedStatement ps = migConn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new SchemaRlsRow(
                        rs.getString("table_name"),
                        rs.getBoolean("rls_enabled"),
                        rs.getBoolean("force_rls"),
                        rs.getString("table_owner")));
            }
        }
        return Collections.unmodifiableList(rows);
    }

    /**
     * Fails loudly if any table carrying a {@code tenant_id} column (other than global domain lookup)
     * lacks {@code ENABLE ROW LEVEL SECURITY}, {@code FORCE ROW LEVEL SECURITY}, or the expected owner.
     */
    public void assertAllTenantTablesForceRlsProtected(
            Connection migConn, Set<String> expectedTenantScopedTables, String expectedTableOwner) throws Exception {
        List<SchemaRlsRow> discovered = discoverAndVerifyAllTenantRlsTables(migConn);
        List<SchemaRlsRow> tenantScopedTables = discovered.stream()
                .filter(r -> !"tenant_domains".equals(r.tableName()))
                .toList();
        Set<String> actualNames =
                tenantScopedTables.stream().map(SchemaRlsRow::tableName).collect(java.util.stream.Collectors.toSet());
        assertThat(actualNames).as("Tenant-scoped tables discovered in schema").isEqualTo(expectedTenantScopedTables);
        for (SchemaRlsRow row : tenantScopedTables) {
            assertThat(row.rlsEnabled())
                    .as("ENABLE ROW LEVEL SECURITY missing on %s", row.tableName())
                    .isTrue();
            assertThat(row.forceRls())
                    .as("FORCE ROW LEVEL SECURITY missing on %s", row.tableName())
                    .isTrue();
            assertThat(row.tableOwner())
                    .as("Table owner for %s", row.tableName())
                    .isEqualTo(expectedTableOwner);
        }
    }

    public void assertNoSensitiveMaterial(String serializedPayload, String... forbiddenSecrets) {
        if (serializedPayload == null) {
            return;
        }
        assertThat(serializedPayload).doesNotContain("$argon2id$");
        for (String secret : forbiddenSecrets) {
            if (secret != null && !secret.isBlank()) {
                assertThat(serializedPayload).doesNotContain(secret);
            }
        }
    }

    public static String generateTotpCode(String base32Secret, Instant atInstant) throws Exception {
        byte[] rawSecret = decodeBase32(base32Secret);
        TimeBasedOneTimePasswordGenerator generator = new TimeBasedOneTimePasswordGenerator(Duration.ofSeconds(30), 6);
        int code = generator.generateOneTimePassword(new SecretKeySpec(rawSecret, "HmacSHA1"), atInstant);
        return String.format(java.util.Locale.ROOT, "%06d", code);
    }

    public static void assertForbiddenCode(MvcResult result, ApiErrorCode expectedCode) throws Exception {
        assertThat(result.getResponse().getStatus()).isBetween(400, 499);
        assertThat(result.getResponse().getContentAsString()).contains("\"" + expectedCode.name() + "\"");
    }

    private LoginResponseBundle executeLogin(
            String origin, StoreFixture optionalStore, String cookieName, String email, String password)
            throws Exception {
        CsrfTokenBundle csrf = fetchCsrf(origin, optionalStore);
        MockHttpServletRequestBuilder req = post("/api/v1/auth/login")
                .header("Origin", origin)
                .header("X-CSRF-Token", csrf.token())
                .cookie(csrf.cookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", password)));
        if (optionalStore != null) {
            applySignedInternalHeaders(req, "POST", "/api/v1/auth/login", optionalStore.primaryHost());
        }
        MvcResult res = mockMvc().perform(req).andExpect(status().isOk()).andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return new LoginResponseBundle(
                json,
                res.getResponse().getCookie(cookieName),
                json.path("csrfToken").asString());
    }

    private EnrolledMfa performMfaEnrollment(String origin, Cookie initialCookie, String initialCsrf, String cookieName)
            throws Exception {
        MvcResult enrollRes = mockMvc()
                .perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", origin)
                        .header("X-CSRF-Token", initialCsrf)
                        .cookie(initialCookie))
                .andExpect(status().isOk())
                .andReturn();
        String secret = jsonMapper
                .readTree(enrollRes.getResponse().getContentAsString())
                .path("manualEntrySecret")
                .asString();
        String code = generateTotpCode(secret, clock.instant());
        MvcResult confirmRes = mockMvc()
                .perform(post("/api/v1/auth/mfa/enroll/confirm")
                        .header("Origin", origin)
                        .header("X-CSRF-Token", initialCsrf)
                        .cookie(initialCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(confirmRes.getResponse().getContentAsString());
        List<String> recovery = new ArrayList<>();
        json.path("recoveryCodes").forEach(node -> recovery.add(node.asString()));
        Cookie updatedCookie = confirmRes.getResponse().getCookie(cookieName);
        if (updatedCookie == null) {
            updatedCookie = initialCookie;
        }
        String updatedCsrf = json.path("csrfToken").asString();
        if (updatedCsrf == null || updatedCsrf.isBlank()) {
            updatedCsrf = initialCsrf;
        }
        return new EnrolledMfa(secret, updatedCookie, updatedCsrf, List.copyOf(recovery));
    }

    private static byte[] decodeBase32(String base32) {
        String clean = base32.trim().toUpperCase(java.util.Locale.ROOT).replace("=", "");
        byte[] out = new byte[(clean.length() * 5) / 8];
        int buffer = 0;
        int bitsLeft = 0;
        int index = 0;
        for (int i = 0; i < clean.length(); i++) {
            int val = BASE32_ALPHABET.indexOf(clean.charAt(i));
            if (val < 0) {
                throw new IllegalArgumentException("Invalid Base32 char");
            }
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out[index++] = (byte) ((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out;
    }

    private static int queryCount(Connection conn, String sql, UUID param) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getInt(1);
            }
        }
    }

    private static long queryLong(Connection conn, String sql, UUID param) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    public record StoreFixture(UUID tenantId, String slug, String name, String primaryHost, String storefrontOrigin) {}

    public record CsrfTokenBundle(String token, Cookie cookie) {}

    public static final class MerchantSessionFixture {
        private final UUID userId;
        private final String email;
        private final AtomicReference<Cookie> sessionCookie;
        private final AtomicReference<String> csrfToken;
        private final String authState;
        private final String totpSecret;
        private final List<String> recoveryCodes;

        public MerchantSessionFixture(
                UUID userId,
                String email,
                Cookie sessionCookie,
                String csrfToken,
                String authState,
                String totpSecret,
                List<String> recoveryCodes) {
            this.userId = userId;
            this.email = email;
            this.sessionCookie = new AtomicReference<>(sessionCookie);
            this.csrfToken = new AtomicReference<>(csrfToken);
            this.authState = authState;
            this.totpSecret = totpSecret;
            this.recoveryCodes = recoveryCodes;
        }

        public UUID userId() {
            return userId;
        }

        public String email() {
            return email;
        }

        public Cookie sessionCookie() {
            return sessionCookie.get();
        }

        public String csrfToken() {
            return csrfToken.get();
        }

        public String authState() {
            return authState;
        }

        public String totpSecret() {
            return totpSecret;
        }

        public List<String> recoveryCodes() {
            return recoveryCodes;
        }

        public void rotateSession(Cookie nextCookie, String nextCsrf) {
            if (nextCookie != null) {
                this.sessionCookie.set(nextCookie);
            }
            if (nextCsrf != null && !nextCsrf.isBlank()) {
                this.csrfToken.set(nextCsrf);
            }
        }
    }

    public record ShopperSessionFixture(
            UUID tenantId, UUID userId, String email, Cookie sessionCookie, String csrfToken) {}

    public static final class PlatformSessionFixture {
        private final UUID userId;
        private final String email;
        private final AtomicReference<Cookie> sessionCookie;
        private final AtomicReference<String> csrfToken;
        private final String totpSecret;
        private final List<String> recoveryCodes;

        public PlatformSessionFixture(
                UUID userId,
                String email,
                Cookie sessionCookie,
                String csrfToken,
                String totpSecret,
                List<String> recoveryCodes) {
            this.userId = userId;
            this.email = email;
            this.sessionCookie = new AtomicReference<>(sessionCookie);
            this.csrfToken = new AtomicReference<>(csrfToken);
            this.totpSecret = totpSecret;
            this.recoveryCodes = recoveryCodes;
        }

        public UUID userId() {
            return userId;
        }

        public String email() {
            return email;
        }

        public Cookie sessionCookie() {
            return sessionCookie.get();
        }

        public String csrfToken() {
            return csrfToken.get();
        }

        public String totpSecret() {
            return totpSecret;
        }

        public List<String> recoveryCodes() {
            return recoveryCodes;
        }

        public void rotateSession(Cookie nextCookie, String nextCsrf) {
            if (nextCookie != null) {
                this.sessionCookie.set(nextCookie);
            }
            if (nextCsrf != null && !nextCsrf.isBlank()) {
                this.csrfToken.set(nextCsrf);
            }
        }
    }

    public record CreateInvitationResponse(UUID invitationId, String rawToken, String acceptUrl) {}

    public record DualTenantScenario(
            StoreFixture kitroom,
            StoreFixture loomcraft,
            MerchantSessionFixture kitroomOwner,
            MerchantSessionFixture loomcraftOwner,
            MerchantSessionFixture sharedMerchant,
            MerchantSessionFixture kitroomSupport,
            UUID sharedKitroomMembershipId,
            UUID kitroomSupportMembershipId,
            UUID sharedLoomcraftMembershipId,
            ShopperSessionFixture kitroomShopper,
            ShopperSessionFixture loomcraftShopper,
            PlatformSessionFixture platformRequester,
            PlatformSessionFixture platformApprover,
            UUID kitroomGrantId) {}

    public record TenantDbSnapshot(
            UUID tenantId,
            int membershipCount,
            long membershipVersionSum,
            int activeMemberships,
            int invitationCount,
            int pendingInvitations,
            int outboxCount,
            int shopperIdentities,
            int activeShopperSessions,
            int auditCount) {}

    public record CatalogTenantDbSnapshot(
            UUID tenantId,
            int productCount,
            long productVersionSum,
            int sizeGuideCount,
            long sizeGuideVersionSum,
            int attributeCount,
            int variantCount,
            long variantVersionSum,
            int imageCount,
            long imageVersionSum,
            int categoryCount,
            long categoryVersionSum,
            int collectionCount,
            long collectionVersionSum,
            int addonCount,
            long addonVersionSum,
            int productAddonCount,
            int themeCount,
            int pageCount,
            int auditCount) {}

    public record SchemaRlsRow(String tableName, boolean rlsEnabled, boolean forceRls, String tableOwner) {}

    @FunctionalInterface
    public interface RuntimeSqlCallback<T> {
        T apply(Connection appRuntimeConn) throws Exception;
    }

    private record LoginResponseBundle(JsonNode body, Cookie sessionCookie, String csrfToken) {}

    private record EnrolledMfa(String totpSecret, Cookie sessionCookie, String csrfToken, List<String> recoveryCodes) {}
}
