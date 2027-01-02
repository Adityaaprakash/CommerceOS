package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.platformops.application.PlanCatalogService;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.SubscriptionDetailRecord;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.TransitionUpdateCommand;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL verification for Phase 10D.1 (10D1-01..10D1-20): authoritative plan resolution,
 * trial snapshot compatibility, immutable terms history, RBAC, cross-tenant isolation,
 * concurrency, optimistic locking, FailClosedEntitlementChecker preservation, and populated
 * V066 -> V067 upgrade.
 */
class SubscriptionBillingFoundationIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String SUBSCRIPTION_PATH = "/api/v1/merchant/subscription";
    private static final UUID STARTER_PLAN_ID = UUID.fromString("a1000000-0000-0000-0000-000000000001");
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private SubscriptionJdbcRepository subscriptionRepository;

    @Autowired
    private PlanCatalogService planCatalogService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private EntitlementChecker entitlementChecker;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void enforcesAuthoritativeReadContractRbacAndCrossTenantIsolation() throws Exception {
        String s = uniqueSuffix();
        String pw = "SubTest#" + UUID.randomUUID().toString().substring(0, 12);
        String oaEmail = "sub-oa-" + s + "@brand.test";
        String obEmail = "sub-ob-" + s + "@brand.test";
        String maEmail = "sub-ma-" + s + "@brand.test";
        String faEmail = "sub-fa-" + s + "@brand.test";
        LoginResult ownerA = enrollMfa(registerAndVerifyMerchant(oaEmail, pw, "Owner A"));
        LoginResult ownerB = enrollMfa(registerAndVerifyMerchant(obEmail, pw, "Owner B"));
        LoginResult managerA = enrollMfa(registerAndVerifyMerchant(maEmail, pw, "Manager A"));
        LoginResult financeA = enrollMfa(registerAndVerifyMerchant(faEmail, pw, "Finance A"));

        UUID tenantA = provisionStore("sub-a-" + s, "Store A", oaEmail);
        UUID tenantB = provisionStore("sub-b-" + s, "Store B", obEmail);
        addMembership(tenantA, oaEmail, SystemRole.OWNER);
        addMembership(tenantB, obEmail, SystemRole.OWNER);
        addMembership(tenantA, maEmail, SystemRole.MANAGER);
        addMembership(tenantA, faEmail, SystemRole.FINANCE);

        assertOwnerSubscriptionRead(ownerA, tenantA);
        mockMvc.perform(get(SUBSCRIPTION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(managerA.sessionCookie())
                        .header("X-Tenant-Id", tenantA.toString()))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(SUBSCRIPTION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(financeA.sessionCookie())
                        .header("X-Tenant-Id", tenantA.toString()))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(SUBSCRIPTION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(ownerB.sessionCookie())
                        .header("X-Tenant-Id", tenantA.toString()))
                .andExpect(status().isForbidden());

        Instant now = testClock.instant();
        PlanDefinition starter = planCatalogService.resolveSelectablePlan("STARTER", 1, now);
        assertThat(starter.monthlyPricePaise()).isEqualTo(79900L);
        assertThatThrownBy(() -> planCatalogService.resolveSelectablePlan("ENTERPRISE", null, now))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> planCatalogService.resolveSelectablePlan("STARTER", 99, now))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
    }

    @Test
    void enforcesConcurrencyOptimisticLockImmutableHistoryAnd10eGate() throws Exception {
        String s = uniqueSuffix();
        String pw = "SubConc#" + UUID.randomUUID().toString().substring(0, 12);
        String oaEmail = "sub-ca-" + s + "@brand.test";
        String obEmail = "sub-cb-" + s + "@brand.test";
        registerAndVerifyMerchant(oaEmail, pw, "Owner CA");
        registerAndVerifyMerchant(obEmail, pw, "Owner CB");
        UUID tenantA = provisionStore("sub-ca-" + s, "Store CA", oaEmail);
        UUID tenantB = provisionStore("sub-cb-" + s, "Store CB", obEmail);
        Instant now = testClock.instant();

        assertThat(countConcurrentTrialInserts(tenantA, now)).isZero();
        assertConflictingEffectiveInsertRejected(tenantA, now);

        SubscriptionDetailRecord detailA = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA,
                () -> subscriptionRepository
                        .findEffectiveOrLatestDetail(tenantA)
                        .orElseThrow());
        assertThat(tenantTxExecutor.executeInTenantTransaction(
                        tenantA,
                        () -> subscriptionRepository.applyTransitionInTx(new TransitionUpdateCommand(
                                tenantA,
                                detailA.id(),
                                detailA.version() + 99,
                                SubscriptionState.CANCELLED,
                                detailA.periodStart(),
                                detailA.periodEnd(),
                                detailA.trialEnd(),
                                null,
                                null,
                                null,
                                null,
                                null,
                                false,
                                now,
                                null,
                                "stale-writer",
                                now))))
                .isEmpty();

        assertTermsHistoryImmutable();

        SubscriptionDetailRecord detailB = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantB,
                () -> subscriptionRepository
                        .findEffectiveOrLatestDetail(tenantB)
                        .orElseThrow());
        assertThat(detailB.tenantId()).isEqualTo(tenantB);
        Integer crossCount = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantB,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.subscriptions WHERE id = :id")
                        .param("id", detailA.id())
                        .query(Integer.class)
                        .single());
        assertThat(crossCount).isZero();

        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantA)).isEqualTo("ENFORCED");
        entitlementChecker.requireWithinLimit(tenantA, "max_products", 1L);
        assertThatThrownBy(() -> entitlementChecker.requireFeatureEnabled(tenantA, "custom_domain_enabled"))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.FORBIDDEN);

        Integer orderCount = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.orders WHERE tenant_id = :t")
                        .param("t", tenantA)
                        .query(Integer.class)
                        .single());
        assertThat(orderCount).isZero();
    }

    @Test
    void populatedV066ToV067UpgradeBackfillsSnapshotAndPreservesForceRls() throws Exception {
        String bootPw = "Boot_" + UUID.randomUUID().toString().replace("-", "");
        String migPw = "Mig_" + UUID.randomUUID().toString().replace("-", "");
        String appPw = "App_" + UUID.randomUUID().toString().replace("-", "");
        try (PostgreSQLContainer pg = new PostgreSQLContainer("postgres:16.15-alpine")
                .withDatabaseName("commerceos")
                .withUsername("commerceos_admin")
                .withPassword(bootPw)
                .withEnv("POSTGRES_INITDB_ARGS", "--encoding=UTF8 --locale=C.UTF-8")
                .withEnv("COMMERCEOS_MIGRATION_USER", "migration_owner")
                .withEnv("COMMERCEOS_MIGRATION_PASSWORD", migPw)
                .withEnv("COMMERCEOS_RUNTIME_USER", "app_runtime")
                .withEnv("COMMERCEOS_RUNTIME_PASSWORD", appPw)
                .withEnv("COMMERCEOS_LOOKUP_USER", "rls_lookup_owner")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(CommerceOsApplicationTests.resolveBootstrapScript(), 0755),
                        "/docker-entrypoint-initdb.d/01-init-roles.sh")) {
            pg.start();
            Flyway.configure()
                    .dataSource(pg.getJdbcUrl(), "migration_owner", migPw)
                    .locations("classpath:db/migration")
                    .target("066")
                    .cleanDisabled(true)
                    .load()
                    .migrate();

            UUID tid = UUID.randomUUID();
            UUID sid = UUID.randomUUID();
            seedPreV067Trial(pg.getJdbcUrl(), migPw, tid, sid);

            var upgrade = Flyway.configure()
                    .dataSource(pg.getJdbcUrl(), "migration_owner", migPw)
                    .locations("classpath:db/migration")
                    .target("067")
                    .cleanDisabled(true)
                    .validateOnMigrate(true)
                    .load()
                    .migrate();
            assertThat(upgrade.migrationsExecuted).isEqualTo(1);
            assertThat(upgrade.targetSchemaVersion).isEqualTo("067");
            assertBackfilledSnapshotAndRls(pg.getJdbcUrl(), migPw, tid, sid);
        }
    }

    private void assertOwnerSubscriptionRead(LoginResult owner, UUID tenantId) throws Exception {
        mockMvc.perform(get(SUBSCRIPTION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(owner.sessionCookie())
                        .header("X-Tenant-Id", tenantId.toString()))
                .andExpect(status().isOk())
                .andExpect(header().exists("ETag"))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.tenantId").value(tenantId.toString()))
                .andExpect(jsonPath("$.summary.planCode").value("STARTER"))
                .andExpect(jsonPath("$.summary.state").value("TRIALING"))
                .andExpect(jsonPath("$.summary.provisionalCommercialPolicy").value(true))
                .andExpect(jsonPath("$.summary.entitlementEnforcementGate").value("ENFORCED"))
                .andExpect(jsonPath("$.planVersion").value(1))
                .andExpect(jsonPath("$.billingInterval").value("MONTHLY"))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.unitPricePaise").value(79900))
                .andExpect(jsonPath("$.pricingProvisional").value(true))
                .andExpect(jsonPath("$.providerLinked").value(false))
                .andExpect(jsonPath("$.availablePlans.length()").value(3))
                .andExpect(jsonPath("$.termsHistory.length()").value(1))
                .andExpect(jsonPath("$.termsHistory[0].eventKind").value("TRIAL_STARTED"))
                .andExpect(jsonPath("$.termsHistory[0].baseAmountPaise").value(79900));

        mockMvc.perform(get(SUBSCRIPTION_PATH + "/plans")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(owner.sessionCookie())
                        .header("X-Tenant-Id", tenantId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].code").value("STARTER"))
                .andExpect(jsonPath("$[0].trialEligible").value(true))
                .andExpect(jsonPath("$[1].code").value("GROWTH"))
                .andExpect(jsonPath("$[2].code").value("PRO"));
    }

    private UUID provisionStore(String slug, String name, String ownerEmail) {
        return provisioningService
                .provisionTenant(new ProvisionTenantCommand(slug, slug, name, "Asia/Kolkata", ownerEmail, name))
                .tenantId();
    }

    private int countConcurrentTrialInserts(UUID tenantId, Instant now) throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        int insertedCount = 0;
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return tenantTxExecutor.executeInTenantTransaction(
                            tenantId,
                            () -> subscriptionRepository.ensureInitialTrialSubscription(
                                    tenantId, STARTER_PLAN_ID, now, now.plusSeconds(86_400L * 14), now));
                }));
            }
            gate.countDown();
            for (Future<Boolean> f : futures) {
                if (f.get(10, TimeUnit.SECONDS)) {
                    insertedCount++;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return insertedCount;
    }

    private void assertConflictingEffectiveInsertRejected(UUID tenantId, Instant now) {
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(
                        tenantId,
                        () -> jdbcClient
                                .sql("""
                                        INSERT INTO public.subscriptions (
                                            id, tenant_id, plan_id, state, period_start, period_end,
                                            trial_end, version, created_at, updated_at
                                        ) VALUES (
                                            :id, :t, :p, 'PENDING_AUTHORIZATION', :now, :end,
                                            NULL, 1, :now, :now
                                        )
                                        """)
                                .param("id", UUID.randomUUID())
                                .param("t", tenantId)
                                .param("p", STARTER_PLAN_ID)
                                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                                .param("end", OffsetDateTime.ofInstant(now.plusSeconds(86_400L * 30), ZoneOffset.UTC))
                                .update()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void assertTermsHistoryImmutable() throws SQLException {
        try (Connection appConn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_runtime", RUNTIME_PW)) {
            assertThatThrownBy(() -> {
                        try (PreparedStatement ps = appConn.prepareStatement(
                                "UPDATE public.subscription_terms_history SET base_amount_paise = 1")) {
                            ps.executeUpdate();
                        }
                    })
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> {
                        try (PreparedStatement ps =
                                appConn.prepareStatement("DELETE FROM public.subscription_terms_history")) {
                            ps.executeUpdate();
                        }
                    })
                    .isInstanceOf(SQLException.class);
        }
    }

    private static void seedPreV067Trial(String jdbcUrl, String migPw, UUID tid, UUID sid) throws SQLException {
        String tenantSql = """
                INSERT INTO public.tenants (
                    id, slug, name, status, storefront_published,
                    timezone, currency, provision_key, created_at, updated_at
                ) VALUES (?, ?, 'PreV67 Store', 'ACTIVE', false, 'Asia/Kolkata', 'INR', ?, now(), now())
                """;
        String subSql = """
                INSERT INTO public.subscriptions (
                    id, tenant_id, plan_id, state, period_start,
                    period_end, trial_end, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, 'TRIALING', now(),
                    now() + interval '14 days', now() + interval '14 days', 1, now(), now()
                )
                """;
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "migration_owner", migPw)) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(tenantSql)) {
                ps.setObject(1, tid);
                ps.setString(2, "prev67-" + tid.toString().substring(0, 6));
                ps.setString(3, "prov-" + tid);
                ps.executeUpdate();
            }
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement ps = conn.prepareStatement(subSql)) {
                setT.setString(1, tid.toString());
                setT.execute();
                ps.setObject(1, sid);
                ps.setObject(2, tid);
                ps.setObject(3, STARTER_PLAN_ID);
                ps.executeUpdate();
            }
            conn.commit();
        }
    }

    private static void assertBackfilledSnapshotAndRls(String jdbcUrl, String migPw, UUID tid, UUID sid)
            throws SQLException {
        String subCheck = """
                SELECT plan_code_snapshot, plan_version_snapshot, unit_price_paise,
                       pricing_provisional, currency
                FROM public.subscriptions WHERE id = ?
                """;
        String rlsCheck = """
                SELECT count(*) FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND c.relkind = 'r'
                  AND c.relrowsecurity AND c.relforcerowsecurity
                """;
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "migration_owner", migPw)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement ps = conn.prepareStatement(subCheck)) {
                setT.setString(1, tid.toString());
                setT.execute();
                ps.setObject(1, sid);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).isEqualTo("STARTER");
                    assertThat(rs.getInt(2)).isEqualTo(1);
                    assertThat(rs.getLong(3)).isEqualTo(79900L);
                    assertThat(rs.getBoolean(4)).isTrue();
                    assertThat(rs.getString(5)).isEqualTo("INR");
                }
            }
            try (var st = conn.createStatement();
                    var rs = st.executeQuery(rlsCheck)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(82);
            }
            conn.commit();
        }
    }

    private void addMembership(UUID tenantId, String email, SystemRole role) throws SQLException {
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

    private UUID queryUserId(String email) throws SQLException {
        String sql = "SELECT id FROM public.merchant_users WHERE normalized_email = ?";
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, email.trim().toLowerCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getObject(1, UUID.class);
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
        return Long.toString(System.nanoTime(), 36).substring(0, 4) + SEQ.incrementAndGet();
    }
}
