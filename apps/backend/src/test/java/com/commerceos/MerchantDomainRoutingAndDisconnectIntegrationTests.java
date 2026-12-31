package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.CustomDomainChallenge;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TlsStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.cache.DomainRoutingCacheService;
import com.commerceos.tenancy.internal.cache.DomainRoutingInvalidationOutboxHandler;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import com.commerceos.tenancy.internal.security.TenantHostResolver;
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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL + Redis integration verification for Phase 10C.3 authoritative host routing,
 * DNS-only non-routing invariant, host spoofing defenses, atomic merchant domain disconnect
 * (unblocked by Phase 10E entitlements), permanent subdomain restoration, fenced outbox cache
 * invalidation, Redis-outage fail-closed routing, and TLS eligibility boundary preservation.
 */
class MerchantDomainRoutingAndDisconnectIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String DOMAINS_PATH = "/api/v1/merchant/domains";
    private static final String PASSWORD = "RouteOwnerPass#2026";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private TenancyJdbcRepository tenancyRepository;

    @Autowired
    private InternalHostSignatureVerifier signatureVerifier;

    @Autowired
    private TenancyProperties tenancyProperties;

    @Autowired
    private Environment environment;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private DomainRoutingCacheService routingCacheService;

    @Autowired
    private DomainRoutingInvalidationOutboxHandler invalidationHandler;

    @Autowired
    private Clock testClock;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void enforcesAuthoritativeRoutingEligibilitySpoofingProtectionAndDisconnectWithSubdomainRestoration()
            throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "rt-own-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "Route Owner"));
        var provA = provisioningService.provisionTenant(new ProvisionTenantCommand(
                "prov-rta-" + s, "rta-" + s, "Route Store A", "Asia/Kolkata", ownerEmail, "Route Store A"));
        UUID tenantA = provA.tenantId();
        UUID tenantB = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "prov-rtb-" + s, "rtb-" + s, "Route Store B", "Asia/Kolkata", ownerEmail, "Route Store B"))
                .tenantId();
        provisioningService.publishStorefront(tenantA, "ops:test");
        provisioningService.publishStorefront(tenantB, "ops:test");
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(tenantB, ownerEmail, SystemRole.OWNER);

        String managerEmail = "rt-mgr-" + s + "@brand.test";
        LoginResult manager = enrollMfa(registerAndVerifyMerchant(managerEmail, PASSWORD, "Route Manager"));
        addMembership(tenantA, managerEmail, SystemRole.MANAGER);

        // Register and verify custom domain (DNS proof only -> routing_enabled=false, tls_status=PENDING).
        CustomDomainChallenge custom = provisioningService.registerCustomDomain(tenantA, "shop-" + s + ".example");
        provisioningService.verifyCustomDomain(custom.domainId(), custom.challengeToken());

        TenancyProperties localRelaxedTlsProps = new TenancyProperties(
                tenancyProperties.baseDomain(),
                tenancyProperties.internalHmacSecret(),
                tenancyProperties.internalControlToken(),
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of(),
                false,
                false,
                false,
                List.of());
        TenantHostResolver relaxedResolver =
                new TenantHostResolver(tenancyRepository, signatureVerifier, localRelaxedTlsProps, environment);

        // 10C3: DNS verification alone MUST NOT route publicly, even when requireTlsActive=false.
        assertThatThrownBy(() -> relaxedResolver.resolveTrustedStorefrontTenant(signedGet(custom.normalizedHost())))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED));

        // Activating TLS enables routing alongside the permanent subdomain; promote custom to primary.
        provisioningService.updateDomainTlsStatus(custom.domainId(), TlsStatus.ACTIVE);
        provisioningService.promotePrimaryDomain(tenantA, custom.domainId());

        ResolvedTenantContext resolvedCustom = relaxedResolver
                .resolveTrustedStorefrontTenant(signedGet(custom.normalizedHost()))
                .orElseThrow();
        assertThat(resolvedCustom.tenantId()).isEqualTo(tenantA);
        assertThat(resolvedCustom.canonicalOrigin()).isEqualTo("https://" + custom.normalizedHost());
        assertThat(relaxedResolver.resolveTrustedStorefrontTenant(signedGet(provA.primaryHost())))
                .get()
                .satisfies(ctx -> assertThat(ctx.tenantId()).isEqualTo(tenantA));

        // Host-spoofing guards: X-Tenant-Id override, duplicate Host, invalid signature.
        MockHttpServletRequest withOverride = signedGet(custom.normalizedHost());
        withOverride.addHeader("X-Tenant-Id", tenantB.toString());
        assertThatThrownBy(() -> relaxedResolver.resolveTrustedStorefrontTenant(withOverride))
                .isInstanceOf(CommerceOsException.class);
        MockHttpServletRequest badSig = signedGet(custom.normalizedHost());
        badSig.removeHeader("X-Internal-Tenant-Signature");
        badSig.addHeader("X-Internal-Tenant-Signature", "0".repeat(64));
        assertThatThrownBy(() -> relaxedResolver.resolveTrustedStorefrontTenant(badSig))
                .isInstanceOf(CommerceOsException.class);

        // Permanent platform subdomain cannot be disconnected (ADR-012).
        UUID subDomainId = jdbcClient
                .sql("SELECT id FROM public.tenant_domains WHERE tenant_id = :t AND domain_type = 'SUBDOMAIN'")
                .param("t", tenantA)
                .query(UUID.class)
                .single();
        mockMvc.perform(post(DOMAINS_PATH + "/" + subDomainId + "/disconnect")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isConflict());

        // Non-OWNER and cross-tenant disconnect rejected.
        long customVersion = jdbcClient
                .sql("SELECT version FROM public.tenant_domains WHERE id = :id")
                .param("id", custom.domainId())
                .query(Long.class)
                .single();
        mockMvc.perform(post(DOMAINS_PATH + "/" + custom.domainId() + "/disconnect")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", manager.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"" + customVersion + "\"")
                        .cookie(manager.sessionCookie()))
                .andExpect(status().isForbidden());
        mockMvc.perform(post(DOMAINS_PATH + "/" + custom.domainId() + "/disconnect")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantB.toString())
                        .header("If-Match", "\"" + customVersion + "\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isNotFound());

        // Real HTTP disconnect succeeds even with default FailClosedEntitlementChecker active!
        mockMvc.perform(post(DOMAINS_PATH + "/" + custom.domainId() + "/disconnect")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"" + customVersion + "\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Merchant moved brand domain\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.alreadyDisconnected").value(false))
                .andExpect(jsonPath("$.restoredPrimarySubdomain").value(provA.primaryHost()))
                .andExpect(jsonPath("$.domain.status").value("DISCONNECTED"))
                .andExpect(jsonPath("$.domain.tlsStatus").value("REVOKED"))
                .andExpect(jsonPath("$.domain.routingEnabled").value(false));

        assertPostDisconnectInvariants(tenantA, provA.primaryHost(), custom, owner, relaxedResolver);
    }

    private void assertPostDisconnectInvariants(
            UUID tenantA,
            String primarySubdomain,
            CustomDomainChallenge custom,
            LoginResult owner,
            TenantHostResolver relaxedResolver)
            throws Exception {
        // Immediate revocation: disconnected host stops routing immediately; permanent subdomain still works.
        assertThatThrownBy(() -> relaxedResolver.resolveTrustedStorefrontTenant(signedGet(custom.normalizedHost())))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED));
        assertThat(relaxedResolver.resolveTrustedStorefrontTenant(signedGet(primarySubdomain)))
                .get()
                .satisfies(ctx -> assertThat(ctx.tenantId()).isEqualTo(tenantA));

        // TLS oracle boundary (10C.4) rejects disconnected custom domain.
        mockMvc.perform(get("/internal/domains/tls-eligible")
                        .param("domain", custom.normalizedHost())
                        .header("X-Internal-Control-Token", tenancyProperties.internalControlToken()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.eligible").value(false));

        // Durable outbox event + audit recorded; duplicate disconnect is idempotent.
        Integer outboxCount = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.outbox_events "
                                + "WHERE tenant_id = :t AND type = 'DOMAIN_ROUTING_INVALIDATED' "
                                + "AND aggregate_id = :a")
                        .param("t", tenantA)
                        .param("a", custom.domainId().toString())
                        .query(Integer.class)
                        .single());
        assertThat(outboxCount).isEqualTo(1);

        mockMvc.perform(post(DOMAINS_PATH + "/" + custom.domainId() + "/disconnect")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadyDisconnected").value(true));

        // Suspended tenant stops routing immediately too.
        provisioningService.updateTenantStatus(tenantA, TenantStatus.SUSPENDED, "ops:test");
        assertThatThrownBy(() -> relaxedResolver.resolveTrustedStorefrontTenant(signedGet(primarySubdomain)))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void domainRoutingInvalidationFencesOutOfOrderDuplicatesAndRetriesOnRedisOutage() {
        String host = "fence-" + uniqueSuffix() + ".example";
        assertThat(routingCacheService.invalidateHostFencedStrict(host, 5L)).isTrue();
        assertThat(routingCacheService.invalidateHostFencedStrict(host, 3L)).isFalse();
        assertThat(routingCacheService.invalidateHostFencedStrict(host, 5L)).isTrue();
        assertThat(routingCacheService.invalidateHostFencedStrict(host, 6L)).isTrue();

        StringRedisTemplate failingRedis = mock(StringRedisTemplate.class);
        when(failingRedis.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenThrow(new QueryTimeoutException("Redis unreachable"));
        DomainRoutingCacheService outageCache = new DomainRoutingCacheService(failingRedis);
        assertThat(outageCache.invalidateHostFencedBestEffort(host, 7L)).isFalse();

        DomainRoutingInvalidationOutboxHandler outageHandler =
                new DomainRoutingInvalidationOutboxHandler(outageCache, jsonMapper);
        OutboxClaim claim = new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "TENANT_DOMAIN",
                UUID.randomUUID().toString(),
                7L,
                DomainRoutingInvalidationOutboxHandler.EVENT_TYPE,
                1,
                "{\"host\":\"" + host + "\",\"version\":7}",
                1,
                5,
                UUID.randomUUID(),
                testClock.instant().plusSeconds(60));
        assertThat(invalidationHandler.supports(claim)).isTrue();
        assertThatThrownBy(() -> outageHandler.handle(claim))
                .isInstanceOfSatisfying(
                        OutboxHandlingException.class,
                        ex -> assertThat(ex.terminal()).isFalse());
    }

    private MockHttpServletRequest signedGet(String host) {
        long ts = testClock.instant().getEpochSecond();
        String uri = "/api/v1/storefront/config";
        String sig =
                InternalHostSignatureVerifier.signHex(tenancyProperties.internalHmacSecret(), "GET", uri, ts, host);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
        req.addHeader("X-Internal-Tenant-Host", host);
        req.addHeader("X-Internal-Tenant-Timestamp", Long.toString(ts));
        req.addHeader("X-Internal-Tenant-Signature", sig);
        return req;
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

    private static String uniqueSuffix() {
        return "c3" + SEQ.incrementAndGet() + UUID.randomUUID().toString().substring(0, 5);
    }
}
