package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.DnsTxtResolverPort;
import com.commerceos.tenancy.application.DnsTxtResolverPort.DnsLookupStatus;
import com.commerceos.tenancy.application.DnsTxtResolverPort.DnsTxtLookupResult;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.MerchantDomainDtos.DomainVerificationResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.RegisteredCustomDomainResponse;
import com.commerceos.tenancy.application.MerchantDomainService;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL + Redis integration verification for Phase 10C.2 DNS TXT ownership proof,
 * out-of-transaction lookups, challenge rotation, stale TXT takeover defense, concurrent races,
 * rate limiting, and fail-closed HTTP authorization.
 */
class MerchantDomainDnsVerificationIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String DOMAINS_PATH = "/api/v1/merchant/domains";
    private static final String PASSWORD = "DnsOwnerPass#2026";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private MerchantAuthorizationGuard authorizationGuard;

    @Autowired
    private TenancyJdbcRepository tenancyRepository;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private PublicRateLimiter publicRateLimiter;

    @Autowired
    private com.commerceos.shared.outbox.OutboxPublisher outboxPublisher;

    @Autowired
    private com.commerceos.tenancy.internal.cache.DomainRoutingCacheService routingCacheService;

    @Autowired
    private AuditRecorder auditRecorder;

    @Autowired
    private TenancyProperties tenancyProperties;

    @Autowired
    private Environment environment;

    @Autowired
    private Clock testClock;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void verifiesOutOfTxMultiTxtIdempotencyFailuresTimeoutsRotationAndRoutingRemainsDisabled() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "dns-own-" + s + "@brand.test";
        enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "DNS Owner"));
        UUID tenantA = provisionPublished("dnsa-" + s, "DNS Store A", ownerEmail);
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        AuthenticatedActor actor = merchantActor(ownerEmail);

        AtomicReference<Function<String, DnsTxtLookupResult>> handler =
                new AtomicReference<>(r -> DnsTxtLookupResult.ofStatus(r, DnsLookupStatus.NOT_FOUND));
        AtomicInteger lookupCount = new AtomicInteger();
        DnsTxtResolverPort fakeResolver = recordName -> {
            // 10C2-11: DNS I/O must execute strictly outside active DB transactions.
            assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                    .as("DNS TXT lookup must never hold an open DB transaction")
                    .isFalse();
            lookupCount.incrementAndGet();
            return handler.get().apply(recordName);
        };
        MerchantDomainService service = buildEntitledService(fakeResolver, tenancyProperties);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", DOMAINS_PATH);
        req.setRemoteAddr("198.51.100.10");

        RegisteredCustomDomainResponse reg = service.registerCustomDomain(actor, tenantA, "shop-" + s + ".example");
        UUID domainId = reg.domain().id();
        long version = reg.domain().version();

        // 10C2-09: NXDOMAIN fails 422 and commits attempt counter + error code.
        assertThatThrownBy(() -> service.verifyCustomDomainDns(actor, tenantA, domainId, version, req))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED));
        long v2 = assertAttemptAndError(domainId, 1, "DNS_TXT_NOT_FOUND");

        // 10C2-09: Wrong TXT fails 422 and commits attempt counter + error code.
        handler.set(r -> DnsTxtLookupResult.found(r, List.of("v=spf1 -all", "cos-verify-v1-wrong")));
        assertThatThrownBy(() -> service.verifyCustomDomainDns(actor, tenantA, domainId, v2, req))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED));
        long v3 = assertAttemptAndError(domainId, 2, "DNS_TXT_MISMATCH");

        // 10C2-10: TIMEOUT & SERVFAIL return 503 without losing challenge or mutating status.
        handler.set(r -> DnsTxtLookupResult.ofStatus(r, DnsLookupStatus.TIMEOUT));
        assertThatThrownBy(() -> service.verifyCustomDomainDns(actor, tenantA, domainId, v3, req))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.PROVIDER_UNAVAILABLE));
        long v4 = assertAttemptAndError(domainId, 3, "DNS_LOOKUP_TIMEOUT");

        handler.set(r -> DnsTxtLookupResult.ofStatus(r, DnsLookupStatus.SERVFAIL));
        assertThatThrownBy(() -> service.verifyCustomDomainDns(actor, tenantA, domainId, v4, req))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.PROVIDER_UNAVAILABLE));
        long v5 = assertAttemptAndError(domainId, 4, "DNS_LOOKUP_UNAVAILABLE");

        // 10C2-04 & 10C2-05: Rotating invalidates old token; new token alongside unrelated TXT succeeds.
        RegisteredCustomDomainResponse rotated = service.rotateChallenge(actor, tenantA, domainId, v5, req);
        assertThat(rotated.challengeGeneration()).isEqualTo(2);
        assertThat(rotated.challengeToken()).isNotEqualTo(reg.challengeToken());
        long v6 = rotated.domain().version();

        handler.set(r -> DnsTxtLookupResult.found(r, List.of(reg.challengeToken())));
        assertThatThrownBy(() -> service.verifyCustomDomainDns(actor, tenantA, domainId, v6, req))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED));
        long v7 = assertAttemptAndError(domainId, 5, "DNS_TXT_MISMATCH");

        // 10C2-07, 10C2-08 & 10C2-16: Multiple TXT values succeed; routingEnabled remains FALSE.
        handler.set(r ->
                DnsTxtLookupResult.found(r, List.of("v=spf1 include:mail.example ~all", rotated.challengeToken())));
        DomainVerificationResponse verified = service.verifyCustomDomainDns(actor, tenantA, domainId, v7, req);
        assertThat(verified.verified()).isTrue();
        assertThat(verified.alreadyVerified()).isFalse();
        assertThat(verified.routingEnabled()).isFalse();
        assertThat(verified.domain().status()).isEqualTo("VERIFIED");
        assertThat(verified.domain().tlsStatus()).isEqualTo("PENDING");

        Boolean hashCleared = jdbcClient
                .sql("SELECT challenge_hash IS NULL FROM public.tenant_domains WHERE id = :id")
                .param("id", domainId)
                .query(Boolean.class)
                .single();
        assertThat(hashCleared).isTrue();

        String verifyAudit = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA,
                () -> jdbcClient
                        .sql("SELECT safe_diff::text FROM public.audit_logs "
                                + "WHERE tenant_id = :t AND action = 'CUSTOM_DOMAIN_VERIFIED' AND resource = :r")
                        .param("t", tenantA)
                        .param("r", "domain:" + domainId)
                        .query(String.class)
                        .single());
        assertThat(verifyAudit).doesNotContain(rotated.challengeToken());

        // 10C2-15: Duplicate verify is idempotent and skips DNS lookup entirely.
        int countBefore = lookupCount.get();
        DomainVerificationResponse replay = service.verifyCustomDomainDns(
                actor, tenantA, domainId, verified.domain().version(), req);
        assertThat(replay.verified()).isTrue();
        assertThat(replay.alreadyVerified()).isTrue();
        assertThat(lookupCount.get()).isEqualTo(countBefore);
    }

    @Test
    void blocksStaleTxtTakeoverConcurrentRotationConcurrentDisconnectExpiryAndRateLimits() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "dns-sec-" + s + "@brand.test";
        enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "DNS Sec Owner"));
        UUID tenantA = provisionPublished("dnssa-" + s, "DNS Sec A", ownerEmail);
        UUID tenantB = provisionPublished("dnssb-" + s, "DNS Sec B", ownerEmail);
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(tenantB, ownerEmail, SystemRole.OWNER);
        AuthenticatedActor actor = merchantActor(ownerEmail);

        // 10C2-12: Tenant A's TXT proof stays in DNS; Tenant B cannot verify its pending row with it.
        AtomicReference<String> publishedTxt = new AtomicReference<>("");
        AtomicReference<Runnable> duringLookupHook = new AtomicReference<>(() -> {});
        DnsTxtResolverPort hookResolver = r -> {
            duringLookupHook.get().run();
            return DnsTxtLookupResult.found(r, List.of(publishedTxt.get()));
        };
        MerchantDomainService service = buildEntitledService(hookResolver, tenancyProperties);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", DOMAINS_PATH);
        req.setRemoteAddr("198.51.100.20");

        RegisteredCustomDomainResponse regA =
                service.registerCustomDomain(actor, tenantA, "takeover-" + s + ".example");
        publishedTxt.set(regA.challengeToken());
        provisioningService.disconnectDomain(regA.domain().id());

        UUID tenantBDomainId = UUID.randomUUID();
        String tenantBToken = MerchantDomainService.generateChallengeToken();
        String tenantBHost = "takeover-b-" + s + ".example";
        String tenantBHash =
                MerchantDomainService.computeChallengeDigest(tenantB, tenantBDomainId, tenantBHost, 1, tenantBToken);
        tenancyRepository.insertTenantDomain(
                tenantBDomainId,
                tenantB,
                tenantBHost,
                com.commerceos.tenancy.application.TenantModels.DomainType.CUSTOM,
                tenantBHash,
                1,
                testClock.instant().plus(Duration.ofHours(24)),
                com.commerceos.tenancy.application.TenantModels.DomainStatus.PENDING,
                null,
                com.commerceos.tenancy.application.TenantModels.TlsStatus.PENDING,
                false,
                false,
                actor.userId(),
                testClock.instant());
        assertThatThrownBy(() -> service.verifyCustomDomainDns(actor, tenantB, tenantBDomainId, 1L, req))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED));

        // 10C2-13: Concurrent rotation during DNS lookup fails verify 409, leaving rotated PENDING challenge.
        RegisteredCustomDomainResponse rotRace =
                service.registerCustomDomain(actor, tenantA, "rotrace-" + s + ".example");
        publishedTxt.set(rotRace.challengeToken());
        duringLookupHook.set(() -> {
            duringLookupHook.set(() -> {});
            service.rotateChallenge(actor, tenantA, rotRace.domain().id(), 1L, req);
        });
        assertThatThrownBy(() -> service.verifyCustomDomainDns(
                        actor, tenantA, rotRace.domain().id(), 1L, req))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.CONFLICT));
        assertThat(tenancyRepository.findDomainByIdForTenant(
                        tenantA, rotRace.domain().id()))
                .get()
                .satisfies(d -> {
                    assertThat(d.status().name()).isEqualTo("PENDING");
                    assertThat(d.challengeGeneration()).isEqualTo(2);
                });

        // 10C2-14: Concurrent disconnect during DNS lookup fails verify 409, leaving DISCONNECTED.
        RegisteredCustomDomainResponse discRace =
                service.registerCustomDomain(actor, tenantA, "discrace-" + s + ".example");
        publishedTxt.set(discRace.challengeToken());
        duringLookupHook.set(() -> {
            duringLookupHook.set(() -> {});
            provisioningService.disconnectDomain(discRace.domain().id());
        });
        assertThatThrownBy(() -> service.verifyCustomDomainDns(
                        actor, tenantA, discRace.domain().id(), 1L, req))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.CONFLICT));
        assertThat(tenancyRepository.findDomainByIdForTenant(
                        tenantA, discRace.domain().id()))
                .get()
                .satisfies(d -> {
                    assertThat(d.status().name()).isEqualTo("DISCONNECTED");
                    assertThat(d.routingEnabled()).isFalse();
                });

        // 10C2-06: Expired challenge rejected 409 and records CHALLENGE_EXPIRED.
        RegisteredCustomDomainResponse exp = service.registerCustomDomain(actor, tenantA, "expired-" + s + ".example");
        jdbcClient
                .sql("UPDATE public.tenant_domains SET challenge_expires_at = :past WHERE id = :id")
                .param("past", java.sql.Timestamp.from(testClock.instant().minusSeconds(60)))
                .param("id", exp.domain().id())
                .update();
        assertThatThrownBy(() -> service.verifyCustomDomainDns(
                        actor, tenantA, exp.domain().id(), 1L, req))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.CONFLICT));
        assertAttemptAndError(exp.domain().id(), 1, "CHALLENGE_EXPIRED");

        // 10C2-17: Rate limit via RedisPublicRateLimiter rejects excess calls with 429.
        TenancyProperties tightLimitProps = new TenancyProperties(
                tenancyProperties.baseDomain(),
                tenancyProperties.internalHmacSecret(),
                tenancyProperties.internalControlToken(),
                tenancyProperties.internalSignatureTtl(),
                tenancyProperties.internalSignatureFutureSkew(),
                tenancyProperties.trustForwardedHost(),
                tenancyProperties.trustedProxyCidrs(),
                tenancyProperties.trustedInternalCidrs(),
                tenancyProperties.allowDirectHostResolution(),
                tenancyProperties.requireTlsActive(),
                false,
                tenancyProperties.reservedSubdomains(),
                tenancyProperties.merchantPortalOrigin(),
                tenancyProperties.staffInvitationTtl(),
                tenancyProperties.protectedCustomDomains(),
                tenancyProperties.domainChallengeTtl(),
                1,
                Duration.ofMinutes(5));
        MerchantDomainService limitedService =
                buildEntitledService(r -> DnsTxtLookupResult.ofStatus(r, DnsLookupStatus.NOT_FOUND), tightLimitProps);
        MockHttpServletRequest rlReq = new MockHttpServletRequest("POST", DOMAINS_PATH);
        rlReq.setRemoteAddr("198.51.100.99");
        assertThatThrownBy(() -> limitedService.verifyCustomDomainDns(actor, tenantB, tenantBDomainId, 2L, rlReq))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED));
        assertThatThrownBy(() -> limitedService.verifyCustomDomainDns(actor, tenantB, tenantBDomainId, 3L, rlReq))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.RATE_LIMIT_EXCEEDED));
    }

    @Test
    void httpEndpointsEnforceFailClosedEntitlementRbacAndIfMatchPreconditions() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "dns-http-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "DNS HTTP Owner"));
        UUID tenantA = provisionPublished("dnsh-" + s, "DNS HTTP Store", ownerEmail);
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        UUID domainId = UUID.randomUUID();

        mockMvc.perform(post(DOMAINS_PATH + "/" + domainId + "/verify")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"));

        mockMvc.perform(post(DOMAINS_PATH + "/" + domainId + "/challenge/rotate")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail")
                        .value("Feature 'custom_domain_enabled' is not enabled on the active subscription plan."));

        mockMvc.perform(post(DOMAINS_PATH + "/" + domainId + "/verify")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail")
                        .value("Feature 'custom_domain_enabled' is not enabled on the active subscription plan."));
    }

    private long assertAttemptAndError(UUID domainId, int expectedAttempts, String expectedError) {
        return jdbcClient
                .sql("SELECT version, verification_attempts, last_verification_error_code "
                        + "FROM public.tenant_domains WHERE id = :id")
                .param("id", domainId)
                .query((rs, rowNum) -> {
                    assertThat(rs.getInt("verification_attempts")).isEqualTo(expectedAttempts);
                    assertThat(rs.getString("last_verification_error_code")).isEqualTo(expectedError);
                    return rs.getLong("version");
                })
                .single();
    }

    private MerchantDomainService buildEntitledService(DnsTxtResolverPort resolver, TenancyProperties props) {
        return new MerchantDomainService(
                authorizationGuard,
                tenancyRepository,
                tenantTxExecutor,
                allowAllEntitlements(),
                resolver,
                publicRateLimiter,
                outboxPublisher,
                routingCacheService,
                auditRecorder,
                props,
                environment,
                testClock);
    }

    private AuthenticatedActor merchantActor(String email) throws Exception {
        return new AuthenticatedActor(
                queryUserId(email),
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                testClock.instant(),
                true);
    }

    private UUID provisionPublished(String slug, String name, String email) {
        var result = provisioningService.provisionTenant(
                new ProvisionTenantCommand("prov-" + slug, slug, name, "Asia/Kolkata", email, name));
        provisioningService.publishStorefront(result.tenantId(), "ops:test");
        return result.tenantId();
    }

    private UUID queryUserId(String email) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement st =
                        conn.prepareStatement("SELECT id FROM public.merchant_users WHERE normalized_email = ?")) {
            st.setString(1, email);
            try (ResultSet rs = st.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private void addMembership(UUID tenantId, String email, SystemRole role) throws Exception {
        UUID userId = queryUserId(email);
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement st = conn.prepareStatement("""
                            INSERT INTO public.memberships (
                                id, tenant_id, merchant_user_id, system_role, extra_permissions,
                                status, version, created_at, updated_at
                            ) VALUES (?, ?, ?, ?, '{}'::text[], 'ACTIVE', 1, now(), now())
                            """)) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                st.setObject(1, UUID.randomUUID());
                st.setObject(2, tenantId);
                st.setObject(3, userId);
                st.setString(4, role.name());
                st.executeUpdate();
                conn.commit();
            }
        }
    }

    private LoginResult enrollMfa(LoginResult login) throws Exception {
        MvcResult enrollRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        String secret = jsonMapper
                .readTree(enrollRes.getResponse().getContentAsString())
                .path("manualEntrySecret")
                .asString();
        String code = totpService.formatCodeForInstant(decodeBase32(secret), testClock.instant());
        MvcResult confirmRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll/confirm")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authState").value("AUTHENTICATED"))
                .andReturn();
        JsonNode json = jsonMapper.readTree(confirmRes.getResponse().getContentAsString());
        return new LoginResult(
                json,
                confirmRes.getResponse().getCookie("__Host-cos_merchant"),
                json.path("csrfToken").asString(),
                confirmRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE));
    }

    private static byte[] decodeBase32(String base32) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        String clean = base32.trim().replace("=", "").replace(" ", "").toUpperCase(Locale.ROOT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0;
        int bitsLeft = 0;
        for (int i = 0; i < clean.length(); i++) {
            int val = alphabet.indexOf(clean.charAt(i));
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out.write((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out.toByteArray();
    }

    private static EntitlementChecker allowAllEntitlements() {
        return new EntitlementChecker() {
            @Override
            public void requireFeatureEnabled(UUID tenantId, String featureCode) {}

            @Override
            public void requireWithinLimit(UUID tenantId, String entitlementKey, long requestedUnits) {}

            @Override
            public void requireActiveEntitlementAccess(UUID tenantId) {}

            @Override
            public boolean hasFeatureEnabled(UUID tenantId, String featureCode) {
                return true;
            }

            @Override
            public String resolveEnforcementGateStatus(UUID tenantId) {
                return "ENFORCED";
            }
        };
    }

    private static String uniqueSuffix() {
        return "c2" + SEQ.incrementAndGet() + UUID.randomUUID().toString().substring(0, 5);
    }
}
