package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.MerchantDomainDtos.RegisteredCustomDomainResponse;
import com.commerceos.tenancy.application.MerchantDomainService;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL integration, security, concurrency, RBAC, MFA, fail-closed entitlement,
 * DB invariant, and populated V064 -> V065 upgrade verification for Phase 10C.1.
 */
class MerchantCustomDomainLifecycleIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String DOMAINS_PATH = "/api/v1/merchant/domains";
    private static final String PASSWORD = "DomainOwnerPass#2026";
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
    void enforcesRbacMfaFailClosedEntitlementGlobalUniquenessConcurrencyAndAuditRedaction() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "dom-own-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "Domain Owner"));
        var resA = provisionTenantResult("doma-" + s, "Domain Store A", ownerEmail, true);
        var resB = provisionTenantResult("domb-" + s, "Domain Store B", ownerEmail, true);
        UUID tenantA = resA.tenantId();
        UUID tenantB = resB.tenantId();
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(tenantB, ownerEmail, SystemRole.OWNER);

        String managerEmail = "dom-mgr-" + s + "@brand.test";
        LoginResult manager = enrollMfa(registerAndVerifyMerchant(managerEmail, PASSWORD, "Domain Manager"));
        addMembership(tenantA, managerEmail, SystemRole.MANAGER);

        String catalogEmail = "dom-cat-" + s + "@brand.test";
        LoginResult catalog = enrollMfa(registerAndVerifyMerchant(catalogEmail, PASSWORD, "Domain Catalog"));
        addMembership(tenantA, catalogEmail, SystemRole.CATALOG);

        // 10E.1: List returns permanent subdomain, no challenge hash, and honest PLAN_UPGRADE_REQUIRED for STARTER.
        MvcResult listResult = mockMvc.perform(get(DOMAINS_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.permanentSubdomain").value(resA.primaryHost()))
                .andExpect(jsonPath("$.customDomainEntitlementStatus").value("PLAN_UPGRADE_REQUIRED"))
                .andExpect(jsonPath("$.domains[0].domainType").value("SUBDOMAIN"))
                .andExpect(jsonPath("$.domains[0].permanent").value(true))
                .andExpect(jsonPath("$.domains[0].removable").value(false))
                .andExpect(jsonPath("$.domains[0].routingEnabled").value(true))
                .andReturn();
        assertThat(listResult.getResponse().getContentAsString()).doesNotContain("challengeHash");

        // 10C1-16: Non-OWNER roles denied 403 on list & register.
        for (LoginResult nonOwner : List.of(manager, catalog)) {
            mockMvc.perform(get(DOMAINS_PATH)
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-Tenant-Id", tenantA.toString())
                            .cookie(nonOwner.sessionCookie()))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post(DOMAINS_PATH)
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", nonOwner.csrfToken())
                            .header("X-Tenant-Id", tenantA.toString())
                            .cookie(nonOwner.sessionCookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"hostname\":\"blocked-" + s + ".example\"}"))
                    .andExpect(status().isForbidden());
        }

        // 10C1-15: Unknown/privileged properties rejected with 400 MALFORMED_REQUEST.
        mockMvc.perform(post(DOMAINS_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hostname\":\"shop-" + s
                                + ".example\",\"tenantId\":\"" + tenantB
                                + "\",\"status\":\"VERIFIED\",\"routingEnabled\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));

        // 10C1-16: Stale MFA step-up fails closed with MFA_STEP_UP_REQUIRED.
        String staleEmail = "dom-stale-" + s + "@brand.test";
        LoginResult staleOwner = enrollMfa(registerAndVerifyMerchant(staleEmail, PASSWORD, "Stale Owner"));
        addMembership(tenantA, staleEmail, SystemRole.OWNER);
        Instant past = testClock.instant().minusSeconds(3600);
        jdbcClient
                .sql("UPDATE public.merchant_sessions SET mfa_verified_at = :past WHERE merchant_user_id = "
                        + "(SELECT id FROM public.merchant_users WHERE normalized_email = :email)")
                .param("past", java.sql.Timestamp.from(past))
                .param("email", staleEmail)
                .update();
        mockMvc.perform(post(DOMAINS_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", staleOwner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(staleOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hostname\":\"stale-" + s + ".example\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        // 10C1-11 & 10E.1: AuthoritativeEntitlementChecker rejects STARTER custom domain registration with 403.
        mockMvc.perform(post(DOMAINS_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hostname\":\"gated-" + s + ".example\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void enforcesGlobalUniquenessConcurrencyCrossTenant404AuditRedactionAndDbConstraints() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "dom-lc-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "Lifecycle Owner"));
        UUID tenantA = provisionTenantResult("domla-" + s, "Lifecycle Store A", ownerEmail, true)
                .tenantId();
        UUID tenantB = provisionTenantResult("domlb-" + s, "Lifecycle Store B", ownerEmail, true)
                .tenantId();
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(tenantB, ownerEmail, SystemRole.OWNER);

        MerchantDomainService entitledService = new MerchantDomainService(
                authorizationGuard,
                tenancyRepository,
                tenantTxExecutor,
                allowAllEntitlements(),
                recordName -> com.commerceos.tenancy.application.DnsTxtResolverPort.DnsTxtLookupResult.ofStatus(
                        recordName, com.commerceos.tenancy.application.DnsTxtResolverPort.DnsLookupStatus.NOT_FOUND),
                (scope, tid, req, max, window, policy) -> {},
                outboxPublisher,
                routingCacheService,
                auditRecorder,
                tenancyProperties,
                environment,
                testClock);
        UUID ownerUserId = queryUserId(ownerEmail);
        AuthenticatedActor ownerActor = new AuthenticatedActor(
                ownerUserId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                testClock.instant(),
                true);

        // 10C1-12: Register normalizes trailing dot + uppercase, returns one-time token, routingEnabled=false.
        String rawHost = "  SHOP.Alpha-" + s.toUpperCase(java.util.Locale.ROOT) + ".Example. ";
        RegisteredCustomDomainResponse registered = entitledService.registerCustomDomain(ownerActor, tenantA, rawHost);
        String expectedHost = "shop.alpha-" + s + ".example";
        assertThat(registered.domain().normalizedHost()).isEqualTo(expectedHost);
        assertThat(registered.domain().status()).isEqualTo("PENDING");
        assertThat(registered.domain().tlsStatus()).isEqualTo("PENDING");
        assertThat(registered.domain().routingEnabled()).isFalse();
        assertThat(registered.domain().version()).isEqualTo(1L);
        assertThat(registered.challengeGeneration()).isEqualTo(1);
        assertThat(registered.challengeToken()).startsWith("cos-verify-v1-");
        assertThat(registered.dnsTxtRecordName()).isEqualTo("_commerceos-challenge." + expectedHost);

        String storedHash = jdbcClient
                .sql("SELECT challenge_hash FROM public.tenant_domains WHERE id = :id")
                .param("id", registered.domain().id())
                .query(String.class)
                .single();
        assertThat(storedHash)
                .isEqualTo(MerchantDomainService.computeChallengeDigest(
                        tenantA, registered.domain().id(), expectedHost, 1, registered.challengeToken()));

        // 10C1-19: Audit entry recorded with zero raw challenge token.
        String auditMeta = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA,
                () -> jdbcClient
                        .sql("SELECT safe_diff::text FROM public.audit_logs "
                                + "WHERE tenant_id = :tenantId AND action = 'CUSTOM_DOMAIN_REGISTERED' "
                                + "AND resource = :target")
                        .param("tenantId", tenantA)
                        .param("target", "domain:" + registered.domain().id())
                        .query(String.class)
                        .single());
        assertThat(auditMeta).contains(expectedHost).doesNotContain(registered.challengeToken());

        // GET /domains/{id} returns ETag and omits challenge hash/token; 10C1-17 cross-tenant returns 404.
        MvcResult detailResult = mockMvc.perform(
                        get(DOMAINS_PATH + "/" + registered.domain().id())
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-Tenant-Id", tenantA.toString())
                                .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.normalizedHost").value(expectedHost))
                .andExpect(jsonPath("$.routingEnabled").value(false))
                .andReturn();
        assertThat(detailResult.getResponse().getContentAsString())
                .doesNotContain(registered.challengeToken())
                .doesNotContain(storedHash);
        mockMvc.perform(get(DOMAINS_PATH + "/" + registered.domain().id())
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantB.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isNotFound());

        // 10C1-13 & 10C1-14: Duplicate and concurrent claims produce generic 409 CONFLICT.
        assertThatThrownBy(() -> entitledService.registerCustomDomain(ownerActor, tenantB, expectedHost))
                .isInstanceOfSatisfying(CommerceOsException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.CONFLICT);
                    assertThat(ex.getMessage())
                            .doesNotContain(tenantA.toString())
                            .doesNotContain("Lifecycle Store A");
                });
        assertConcurrentRegistrationConflict(entitledService, ownerActor, tenantA, tenantB, "race-" + s + ".example");

        // 10C1-18: Suspended tenant denied registration; disconnected host invariants enforced.
        UUID suspendedTenant = provisionTenantResult("doms-" + s, "Suspended Store", ownerEmail, false)
                .tenantId();
        addMembership(suspendedTenant, ownerEmail, SystemRole.OWNER);
        provisioningService.updateTenantStatus(suspendedTenant, TenantStatus.SUSPENDED, "ops:test");
        assertThatThrownBy(() ->
                        entitledService.registerCustomDomain(ownerActor, suspendedTenant, "susp-" + s + ".example"))
                .isInstanceOf(CommerceOsException.class);

        UUID disconnectedId = registered.domain().id();
        provisioningService.disconnectDomain(disconnectedId);
        assertThatThrownBy(() -> entitledService.registerCustomDomain(ownerActor, tenantB, expectedHost))
                .isInstanceOfSatisfying(
                        CommerceOsException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.CONFLICT));
        assertDisconnectedDbConstraints(disconnectedId, tenantA);
    }

    private void assertConcurrentRegistrationConflict(
            MerchantDomainService service, AuthenticatedActor actor, UUID tenantA, UUID tenantB, String raceHost)
            throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> f1 = pool.submit(() -> runRaceRegister(service, actor, tenantA, raceHost, ready, go));
            Future<String> f2 = pool.submit(() -> runRaceRegister(service, actor, tenantB, raceHost, ready, go));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<String> outcomes = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
            assertThat(outcomes).containsExactlyInAnyOrder("CREATED", "CONFLICT");
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertDisconnectedDbConstraints(UUID disconnectedId, UUID tenantA) {
        assertThatThrownBy(() -> jdbcClient
                        .sql("UPDATE public.tenant_domains SET routing_enabled = true WHERE id = :id")
                        .param("id", disconnectedId)
                        .update())
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> jdbcClient
                        .sql("UPDATE public.tenant_domains SET primary_flag = true WHERE id = :id")
                        .param("id", disconnectedId)
                        .update())
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> jdbcClient
                        .sql("UPDATE public.tenant_domains SET tls_status = 'ACTIVE' WHERE id = :id")
                        .param("id", disconnectedId)
                        .update())
                .isInstanceOf(Exception.class);
        Integer reservedCount = jdbcClient
                .sql("SELECT count(*) FROM public.reserved_subdomains WHERE original_tenant_id = :id")
                .param("id", tenantA)
                .query(Integer.class)
                .single();
        assertThat(reservedCount).isEqualTo(1);
    }

    @Test
    void populatedV064ToV065UpgradePreservesRowsEnforcesGrantsAndMaintains81ForceRlsTables() throws Exception {
        String bootPass =
                "boot-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String migPass = "mig-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String appPass = "app-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (PostgreSQLContainer pg = new PostgreSQLContainer("postgres:16.15-alpine")
                .withDatabaseName("commerceos_v065_upg")
                .withUsername("commerceos_admin")
                .withPassword(bootPass)
                .withEnv("POSTGRES_INITDB_ARGS", "--encoding=UTF8 --locale=C.UTF-8")
                .withEnv("COMMERCEOS_MIGRATION_USER", "migration_owner")
                .withEnv("COMMERCEOS_MIGRATION_PASSWORD", migPass)
                .withEnv("COMMERCEOS_RUNTIME_USER", "app_runtime")
                .withEnv("COMMERCEOS_RUNTIME_PASSWORD", appPass)
                .withEnv("COMMERCEOS_LOOKUP_USER", "rls_lookup_owner")
                .withCopyFileToContainer(
                        org.testcontainers.utility.MountableFile.forHostPath(
                                CommerceOsApplicationTests.resolveBootstrapScript(), 0755),
                        "/docker-entrypoint-initdb.d/01-init-roles.sh")) {
            pg.start();

            Flyway v064 = Flyway.configure()
                    .dataSource(pg.getJdbcUrl(), "migration_owner", migPass)
                    .locations("classpath:db/migration")
                    .target("064")
                    .cleanDisabled(true)
                    .baselineOnMigrate(false)
                    .load();
            assertThat(v064.migrate().migrationsExecuted).isEqualTo(64);

            // Seed one verified subdomain, one pending custom domain, and one active custom domain pre-V065.
            UUID tenantId = UUID.randomUUID();
            String validHash = "a".repeat(64);
            try (Connection mig = DriverManager.getConnection(pg.getJdbcUrl(), "migration_owner", migPass)) {
                try (PreparedStatement ps = mig.prepareStatement(
                        "INSERT INTO public.tenants (id, slug, name, status, storefront_published, timezone, currency, provision_key, created_at, updated_at) "
                                + "VALUES (?, 'upgstore', 'Upgrade Store', 'ACTIVE', true, 'Asia/Kolkata', 'INR', 'upg-key-1', now(), now())")) {
                    ps.setObject(1, tenantId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = mig.prepareStatement(
                        "INSERT INTO public.tenant_domains (id, tenant_id, normalized_host, domain_type, challenge_hash, status, verified_at, tls_status, primary_flag, created_at, updated_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, now(), now())")) {
                    insertLegacyDomain(
                            ps,
                            UUID.randomUUID(),
                            tenantId,
                            "upgstore.commerceos.test",
                            "SUBDOMAIN",
                            null,
                            "VERIFIED",
                            true,
                            "PENDING",
                            true);
                    insertLegacyDomain(
                            ps,
                            UUID.randomUUID(),
                            tenantId,
                            "pending.upg.example",
                            "CUSTOM",
                            validHash,
                            "PENDING",
                            false,
                            "PENDING",
                            false);
                    insertLegacyDomain(
                            ps,
                            UUID.randomUUID(),
                            tenantId,
                            "live.upg.example",
                            "CUSTOM",
                            validHash,
                            "VERIFIED",
                            true,
                            "ACTIVE",
                            false);
                }
            }

            // Upgrade V064 -> V065 and verify idempotent rerun.
            Flyway latest = Flyway.configure()
                    .dataSource(pg.getJdbcUrl(), "migration_owner", migPass)
                    .locations("classpath:db/migration")
                    .target("065")
                    .cleanDisabled(true)
                    .baselineOnMigrate(false)
                    .load();
            assertThat(latest.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(latest.migrate().migrationsExecuted).isZero();

            try (Connection mig = DriverManager.getConnection(pg.getJdbcUrl(), "migration_owner", migPass)) {
                assertThat(queryInt(
                                mig,
                                "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                                        + "WHERE n.nspname = 'public' AND c.relkind = 'r' AND c.relforcerowsecurity"))
                        .isEqualTo(81);
                assertThat(queryBoolean(
                                mig, "SELECT has_table_privilege('app_runtime', 'public.tenant_domains', 'DELETE')"))
                        .isFalse();
                assertThat(queryBoolean(
                                mig, "SELECT has_table_privilege('app_runtime', 'public.tenant_domains', 'TRUNCATE')"))
                        .isFalse();
                assertThat(
                                queryBoolean(
                                        mig,
                                        "SELECT routing_enabled FROM public.tenant_domains WHERE normalized_host = 'upgstore.commerceos.test'"))
                        .isTrue();
                assertThat(
                                queryBoolean(
                                        mig,
                                        "SELECT routing_enabled FROM public.tenant_domains WHERE normalized_host = 'pending.upg.example'"))
                        .isFalse();
                assertThat(
                                queryInt(
                                        mig,
                                        "SELECT challenge_generation FROM public.tenant_domains WHERE normalized_host = 'pending.upg.example'"))
                        .isEqualTo(1);
                assertThat(
                                queryBoolean(
                                        mig,
                                        "SELECT routing_enabled FROM public.tenant_domains WHERE normalized_host = 'live.upg.example'"))
                        .isTrue();
            }
        }
    }

    private static void insertLegacyDomain(
            PreparedStatement ps,
            UUID id,
            UUID tenantId,
            String host,
            String type,
            String hash,
            String status,
            boolean verified,
            String tlsStatus,
            boolean primary)
            throws SQLException {
        ps.setObject(1, id);
        ps.setObject(2, tenantId);
        ps.setString(3, host);
        ps.setString(4, type);
        ps.setString(5, hash);
        ps.setString(6, status);
        if (verified) {
            ps.setTimestamp(7, java.sql.Timestamp.from(Instant.now()));
        } else {
            ps.setNull(7, java.sql.Types.TIMESTAMP_WITH_TIMEZONE);
        }
        ps.setString(8, tlsStatus);
        ps.setBoolean(9, primary);
        ps.executeUpdate();
    }

    private static String runRaceRegister(
            MerchantDomainService service,
            AuthenticatedActor actor,
            UUID tenantId,
            String host,
            CountDownLatch ready,
            CountDownLatch go) {
        ready.countDown();
        try {
            if (!go.await(5, TimeUnit.SECONDS)) {
                return "TIMEOUT";
            }
            service.registerCustomDomain(actor, tenantId, host);
            return "CREATED";
        } catch (CommerceOsException ex) {
            return ex.errorCode().name();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "INTERRUPTED";
        }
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

    private com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult provisionTenantResult(
            String slug, String name, String email, boolean publish) {
        var result = provisioningService.provisionTenant(
                new ProvisionTenantCommand("prov-" + slug, slug, name, "Asia/Kolkata", email, name));
        if (publish) {
            provisioningService.publishStorefront(result.tenantId(), "ops:test");
        }
        return result;
    }

    private static String uniqueSuffix() {
        return "c1" + SEQ.incrementAndGet() + UUID.randomUUID().toString().substring(0, 6);
    }

    private static int queryInt(Connection conn, String sql) throws SQLException {
        try (var st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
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
                confirmRes.getResponse().getHeaders(org.springframework.http.HttpHeaders.SET_COOKIE));
    }

    private static byte[] decodeBase32(String base32) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        String clean = base32.trim().replace("=", "").replace(" ", "").toUpperCase(java.util.Locale.ROOT);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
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

    private static boolean queryBoolean(Connection conn, String sql) throws SQLException {
        try (var st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getBoolean(1);
        }
    }
}
