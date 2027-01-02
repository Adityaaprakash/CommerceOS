package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.platformops.application.PlanCatalogService;
import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.platformops.internal.entitlement.AuthoritativeEntitlementChecker;
import com.commerceos.platformops.internal.entitlement.EntitlementCacheService;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL + Redis + MockMvc verification for Phase 10E.1:
 * authoritative plan resolution across all 11 seeded entitlement keys, subscription lifecycle
 * boundaries, pinned plan versioning, downgrades, tenant status & context isolation, forged header
 * rejection, and stamp-verified caching with immediate invalidation.
 */
class EntitlementResolutionIntegrationTests extends AbstractAuthIntegrationTest {

    private static final UUID STARTER_PLAN_ID = UUID.fromString("a1000000-0000-0000-0000-000000000001");
    private static final UUID GROWTH_PLAN_ID = UUID.fromString("a1000000-0000-0000-0000-000000000002");
    private static final UUID PRO_PLAN_ID = UUID.fromString("a1000000-0000-0000-0000-000000000003");
    private static final String PASS = "Entitle10E1#Pass!";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private EntitlementChecker entitlementChecker;

    @Autowired
    private EntitlementCacheService entitlementCacheService;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private PlanCatalogService planCatalogService;

    @Autowired
    private SubscriptionJdbcRepository subscriptionRepository;

    @Test
    void authoritativeBeanResolvesAll11SeededKeysAcrossStarterGrowthAndProPlans() throws Exception {
        assertThat(entitlementChecker).isInstanceOf(AuthoritativeEntitlementChecker.class);

        String s = suffix();
        String ownerEmail = "ent-plan-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASS, "Entitlement Owner"));
        UUID ownerId = queryOwnerUserId(ownerEmail);
        UUID tenantId = provisionStore("entp-" + s, "Entitlement Plan Store", ownerEmail, ownerId);

        // 1. STARTER (initial TRIALING plan from V006 + V063)
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("ENFORCED");
        entitlementChecker.requireActiveEntitlementAccess(tenantId);
        assertPlanLimits(tenantId, 100L, 500L, 2L, 1024L, 250L, 90L, false, 0L, 5L, 10L, false);

        // 2. Upgrade to ACTIVE GROWTH
        Instant futureEnd = testClock.instant().plus(Duration.ofDays(30));
        setSubscriptionState(tenantId, GROWTH_PLAN_ID, SubscriptionState.ACTIVE, null, futureEnd, null);
        assertPlanLimits(tenantId, 500L, 2500L, 5L, 5120L, 1500L, 365L, true, 1L, 25L, 50L, true);

        // 3. Upgrade to ACTIVE PRO
        setSubscriptionState(tenantId, PRO_PLAN_ID, SubscriptionState.ACTIVE, null, futureEnd, null);
        assertPlanLimits(tenantId, 2500L, 15000L, 15L, 25600L, 10000L, 730L, true, 1L, 100L, 200L, true);

        // CSV exports remain unbounded when enabled
        entitlementChecker.requireFeatureEnabled(tenantId, "feature_csv_exports");
        entitlementChecker.requireWithinLimit(tenantId, "feature_csv_exports", 1_000_000L);
    }

    @Test
    void enforcesLifecycleDeadlinesPlanVersioningDowngradesInvalidInputsAndFailClosedStates() throws Exception {
        String s = suffix();
        String ownerEmail = "ent-life-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASS, "Lifecycle Owner"));
        UUID ownerId = queryOwnerUserId(ownerEmail);
        UUID tenantId = provisionStore("entl-" + s, "Lifecycle Store", ownerEmail, ownerId);

        // Invalid input bounds fail closed
        assertThatThrownBy(() -> entitlementChecker.requireFeatureEnabled(null, "max_products"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> entitlementChecker.requireFeatureEnabled(tenantId, "  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", -1L))
                .isInstanceOf(IllegalArgumentException.class);

        // Unknown feature key fails closed (403 FORBIDDEN)
        assertForbidden(() -> entitlementChecker.requireFeatureEnabled(tenantId, "nonexistent_feature"));
        assertForbidden(() -> entitlementChecker.requireWithinLimit(tenantId, "nonexistent_feature", 1L));
        assertThat(entitlementChecker.hasFeatureEnabled(tenantId, "nonexistent_feature"))
                .isFalse();

        // Trial exact expiry boundary (TRIALING uses trial_end strictly [start, end))
        Instant trialEnd = testClock.instant().plus(Duration.ofDays(14));
        testClock.setInstant(trialEnd.minusSeconds(1));
        entitlementChecker.requireActiveEntitlementAccess(tenantId);
        testClock.setInstant(trialEnd);
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("SUBSCRIPTION_EXPIRED");
        assertForbidden(() -> entitlementChecker.requireActiveEntitlementAccess(tenantId));
        assertForbidden(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 1L));

        // Reset clock and move to ACTIVE expiring at period_end
        Instant base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        testClock.setInstant(base);
        Instant activeEnd = base.plusSeconds(60);
        setSubscriptionState(tenantId, GROWTH_PLAN_ID, SubscriptionState.ACTIVE, null, activeEnd, null);
        entitlementChecker.requireFeatureEnabled(tenantId, "custom_domain_enabled");
        testClock.setInstant(activeEnd);
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("SUBSCRIPTION_EXPIRED");
        assertForbidden(() -> entitlementChecker.requireFeatureEnabled(tenantId, "custom_domain_enabled"));

        // PAST_DUE allows within grace, denies at exact grace_end
        testClock.setInstant(base);
        Instant graceEnd = base.plus(Duration.ofDays(7));
        setSubscriptionState(tenantId, GROWTH_PLAN_ID, SubscriptionState.PAST_DUE, null, activeEnd, graceEnd);
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("ENFORCED");
        entitlementChecker.requireFeatureEnabled(tenantId, "custom_domain_enabled");
        testClock.setInstant(graceEnd);
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("SUBSCRIPTION_EXPIRED");
        assertForbidden(() -> entitlementChecker.requireFeatureEnabled(tenantId, "custom_domain_enabled"));

        // Non-entitled states MUST fail closed: PENDING_AUTHORIZATION (unverified upgrade!), PAUSED, CANCELLED, EXPIRED
        testClock.setInstant(base);
        Instant futureEnd = base.plus(Duration.ofDays(30));
        setSubscriptionState(tenantId, PRO_PLAN_ID, SubscriptionState.PENDING_AUTHORIZATION, null, futureEnd, null);
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("SUBSCRIPTION_INACTIVE");
        assertForbidden(() -> entitlementChecker.requireFeatureEnabled(tenantId, "custom_domain_enabled"));

        setSubscriptionState(tenantId, PRO_PLAN_ID, SubscriptionState.PAUSED, null, futureEnd, null);
        assertForbidden(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 1L));

        setSubscriptionState(tenantId, PRO_PLAN_ID, SubscriptionState.CANCELLED, null, futureEnd, null);
        assertForbidden(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 1L));

        setSubscriptionState(tenantId, PRO_PLAN_ID, SubscriptionState.EXPIRED, null, futureEnd, null);
        assertForbidden(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 1L));

        // Downgrade PRO -> STARTER clamps quotas immediately
        setSubscriptionState(tenantId, STARTER_PLAN_ID, SubscriptionState.ACTIVE, null, futureEnd, null);
        assertForbidden(() -> entitlementChecker.requireFeatureEnabled(tenantId, "custom_domain_enabled"));
        assertPlanLimitReached(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 101L));

        // Missing subscription row fails closed
        UUID noSubTenant = createTenantWithoutSubscription("nosub-" + s, "No Subscription");
        assertThat(entitlementChecker.resolveEnforcementGateStatus(noSubTenant)).isEqualTo("SUBSCRIPTION_INACTIVE");
        assertForbidden(() -> entitlementChecker.requireWithinLimit(noSubTenant, "max_products", 1L));

        // Plan version pinning & inactive plan rejection
        UUID customPlanV2 = insertVersionedPlan("GROWTH", 99, "ACTIVE", false, 777L);
        setSubscriptionState(tenantId, customPlanV2, SubscriptionState.ACTIVE, null, futureEnd, null);
        entitlementChecker.requireWithinLimit(tenantId, "max_products", 777L);
        assertPlanLimitReached(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 778L));
        // Archive customPlanV2 -> fails closed
        updatePlanStatus(customPlanV2, "ARCHIVED");
        assertForbidden(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 1L));

        // Restored ACTIVE STARTER then RESTRICTED & SUSPENDED tenant status fail closed
        setSubscriptionState(tenantId, STARTER_PLAN_ID, SubscriptionState.ACTIVE, null, futureEnd, null);
        provisioningService.updateTenantStatus(tenantId, TenantStatus.RESTRICTED, "ops:10e1-restricted");
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("TENANT_RESTRICTED");
        assertThatThrownBy(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 1L))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.TENANT_RESTRICTED);

        provisioningService.updateTenantStatus(tenantId, TenantStatus.SUSPENDED, "ops:10e1-suspended");
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("TENANT_SUSPENDED");
        assertThatThrownBy(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 1L))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.TENANT_SUSPENDED);
    }

    @Test
    void enforcesCrossTenantIsolationForgedHeaderRejectionAndCacheInvalidation() throws Exception {
        String s = suffix();
        String ownerEmail = "ent-iso-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASS, "Iso Owner"));
        UUID ownerId = queryOwnerUserId(ownerEmail);

        String otherEmail = "ent-oth-" + s + "@brand.test";
        LoginResult otherOwner = enrollMfa(registerAndVerifyMerchant(otherEmail, PASS, "Other Owner"));
        UUID otherId = queryOwnerUserId(otherEmail);

        UUID proStore = provisionStore("entpro-" + s, "Pro Store", ownerEmail, ownerId);
        UUID starterStore = provisionStore("entst-" + s, "Starter Store", otherEmail, otherId);
        Instant futureEnd = testClock.instant().plus(Duration.ofDays(30));
        setSubscriptionState(proStore, PRO_PLAN_ID, SubscriptionState.ACTIVE, null, futureEnd, null);

        // TenantContextHolder mismatch MUST fail closed immediately
        try (var scope = TenantContextHolder.open(TenantContext.ofId(starterStore))) {
            java.util.Objects.requireNonNull(scope);
            assertThatThrownBy(() -> entitlementChecker.requireWithinLimit(proStore, "max_products", 1L))
                    .isInstanceOf(CommerceOsException.class)
                    .extracting("errorCode")
                    .isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED);
        }

        // Forged X-Tenant-Id across tenants rejected on HTTP merchant endpoints
        mockMvc.perform(get("/api/v1/merchant/domains")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", starterStore.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));

        // Owner accessing own PRO store gets custom domain AVAILABLE & ENFORCED gate, while Starter gets
        // PLAN_UPGRADE_REQUIRED
        mockMvc.perform(get("/api/v1/merchant/domains")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", proStore.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customDomainEntitlementStatus").value("AVAILABLE"));

        mockMvc.perform(get("/api/v1/merchant/domains")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", starterStore.toString())
                        .cookie(otherOwner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customDomainEntitlementStatus").value("PLAN_UPGRADE_REQUIRED"));

        mockMvc.perform(post("/api/v1/merchant/domains")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", otherOwner.csrfToken())
                        .header("X-Tenant-Id", starterStore.toString())
                        .cookie(otherOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hostname\":\"blocked-" + s + ".example\"}"))
                .andExpect(status().isForbidden());

        // Cache hit tracking & immediate PostgreSQL-authoritative invalidation across direct SQL mutation + upgrade
        entitlementCacheService.invalidateAll();
        long missesBefore = entitlementCacheService.cacheMisses();
        long hitsBefore = entitlementCacheService.cacheHits();

        entitlementChecker.requireWithinLimit(starterStore, "max_products", 100L);
        entitlementChecker.requireWithinLimit(starterStore, "max_skus", 500L);
        entitlementChecker.requireWithinLimit(starterStore, "max_storage_mb", 1024L);

        assertThat(entitlementCacheService.cacheMisses()).isEqualTo(missesBefore + 1);
        assertThat(entitlementCacheService.cacheHits()).isGreaterThanOrEqualTo(hitsBefore + 2);

        // Immediately upgrade Starter -> Growth and verify zero stale-cache window even if Redis keys are cleared
        var keys = redisTemplate.keys("cos:ent:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
        setSubscriptionState(starterStore, GROWTH_PLAN_ID, SubscriptionState.ACTIVE, null, futureEnd, null);
        entitlementChecker.requireFeatureEnabled(starterStore, "custom_domain_enabled");
        entitlementChecker.requireWithinLimit(starterStore, "max_products", 500L);

        // Direct SQL downgrade without touching application invalidation hook still invalidates immediately (PG
        // authoritative!)
        setSubscriptionPlanRawSql(starterStore, STARTER_PLAN_ID);
        assertForbidden(() -> entitlementChecker.requireFeatureEnabled(starterStore, "custom_domain_enabled"));
        assertPlanLimitReached(() -> entitlementChecker.requireWithinLimit(starterStore, "max_products", 101L));
    }

    private void assertPlanLimits(
            UUID tenantId,
            long maxProducts,
            long maxSkus,
            long maxStaff,
            long maxStorageMb,
            long maxMonthlyOrders,
            long retentionDays,
            boolean customDomainEnabled,
            long customDomainLimit,
            long maxAddons,
            long maxCoupons,
            boolean badgeRemovable) {
        entitlementChecker.requireWithinLimit(tenantId, "max_products", maxProducts);
        assertPlanLimitReached(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", maxProducts + 1));

        entitlementChecker.requireWithinLimit(tenantId, "max_skus", maxSkus);
        assertPlanLimitReached(() -> entitlementChecker.requireWithinLimit(tenantId, "max_skus", maxSkus + 1));

        entitlementChecker.requireWithinLimit(tenantId, "max_staff_seats", maxStaff);
        assertPlanLimitReached(() -> entitlementChecker.requireWithinLimit(tenantId, "max_staff_seats", maxStaff + 1));

        entitlementChecker.requireWithinLimit(tenantId, "max_storage_mb", maxStorageMb);
        assertPlanLimitReached(
                () -> entitlementChecker.requireWithinLimit(tenantId, "max_storage_mb", maxStorageMb + 1));

        entitlementChecker.requireWithinLimit(tenantId, "max_monthly_orders", maxMonthlyOrders);
        assertPlanLimitReached(
                () -> entitlementChecker.requireWithinLimit(tenantId, "max_monthly_orders", maxMonthlyOrders + 1));

        entitlementChecker.requireWithinLimit(tenantId, "analytics_retention_days", retentionDays);
        assertPlanLimitReached(
                () -> entitlementChecker.requireWithinLimit(tenantId, "analytics_retention_days", retentionDays + 1));

        entitlementChecker.requireFeatureEnabled(tenantId, "feature_addons_enabled");
        entitlementChecker.requireWithinLimit(tenantId, "feature_addons_enabled", maxAddons);
        assertPlanLimitReached(
                () -> entitlementChecker.requireWithinLimit(tenantId, "feature_addons_enabled", maxAddons + 1));

        entitlementChecker.requireFeatureEnabled(tenantId, "feature_coupons_enabled");
        entitlementChecker.requireWithinLimit(tenantId, "feature_coupons_enabled", maxCoupons);
        assertPlanLimitReached(
                () -> entitlementChecker.requireWithinLimit(tenantId, "feature_coupons_enabled", maxCoupons + 1));

        assertThat(entitlementChecker.hasFeatureEnabled(tenantId, "custom_domain_enabled"))
                .isEqualTo(customDomainEnabled);
        if (customDomainEnabled) {
            entitlementChecker.requireFeatureEnabled(tenantId, "custom_domain_enabled");
            entitlementChecker.requireWithinLimit(tenantId, "custom_domain_enabled", customDomainLimit);
            assertPlanLimitReached(() ->
                    entitlementChecker.requireWithinLimit(tenantId, "custom_domain_enabled", customDomainLimit + 1));
        } else {
            assertForbidden(() -> entitlementChecker.requireFeatureEnabled(tenantId, "custom_domain_enabled"));
        }

        assertThat(entitlementChecker.hasFeatureEnabled(tenantId, "remove_platform_badge"))
                .isEqualTo(badgeRemovable);
        if (badgeRemovable) {
            entitlementChecker.requireFeatureEnabled(tenantId, "remove_platform_badge");
        } else {
            assertForbidden(() -> entitlementChecker.requireFeatureEnabled(tenantId, "remove_platform_badge"));
        }
    }

    private UUID provisionStore(String slug, String name, String ownerEmail, UUID ownerId) throws Exception {
        UUID tenantId = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand("prov-" + slug, slug, name, "Asia/Kolkata", ownerEmail, name),
                        ownerId)
                .tenantId();
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement mem = conn.prepareStatement("""
                            INSERT INTO public.memberships (
                                id, tenant_id, merchant_user_id, system_role, extra_permissions,
                                status, version, created_at, updated_at
                            ) VALUES (?, ?, ?, ?, '{}'::text[], 'ACTIVE', 1, now(), now())
                            ON CONFLICT DO NOTHING
                            """)) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                mem.setObject(1, UUID.randomUUID());
                mem.setObject(2, tenantId);
                mem.setObject(3, ownerId);
                mem.setString(4, SystemRole.OWNER.name());
                mem.executeUpdate();
                conn.commit();
            }
        }
        return tenantId;
    }

    private void setSubscriptionState(
            UUID tenantId, UUID planId, SubscriptionState state, Instant trialEnd, Instant periodEnd, Instant graceEnd)
            throws Exception {
        Instant periodStart = testClock.instant().minusSeconds(60);
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement ps = conn.prepareStatement("""
                            UPDATE public.subscriptions
                            SET plan_id = ?,
                                state = ?,
                                period_start = ?,
                                period_end = ?,
                                trial_end = ?,
                                grace_end = ?,
                                expired_at = ?,
                                cancelled_at = ?,
                                version = version + 1,
                                updated_at = now()
                            WHERE tenant_id = ?
                            """)) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                ps.setObject(1, planId);
                ps.setString(2, state.name());
                ps.setTimestamp(3, Timestamp.from(periodStart));
                ps.setTimestamp(4, Timestamp.from(periodEnd));
                ps.setTimestamp(5, trialEnd == null ? null : Timestamp.from(trialEnd));
                ps.setTimestamp(6, graceEnd == null ? null : Timestamp.from(graceEnd));
                ps.setTimestamp(7, state == SubscriptionState.EXPIRED ? Timestamp.from(testClock.instant()) : null);
                ps.setTimestamp(8, state == SubscriptionState.CANCELLED ? Timestamp.from(testClock.instant()) : null);
                ps.setObject(9, tenantId);
                assertThat(ps.executeUpdate()).isEqualTo(1);
                conn.commit();
            }
        }
        entitlementCacheService.invalidateTenant(tenantId);
    }

    private void setSubscriptionPlanRawSql(UUID tenantId, UUID planId) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement ps = conn.prepareStatement(
                            "UPDATE public.subscriptions SET plan_id = ?, version = version + 1, updated_at = now() WHERE tenant_id = ?")) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                ps.setObject(1, planId);
                ps.setObject(2, tenantId);
                assertThat(ps.executeUpdate()).isEqualTo(1);
                conn.commit();
            }
        }
    }

    private UUID createTenantWithoutSubscription(String slug, String name) throws Exception {
        UUID tenantId = UUID.randomUUID();
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO public.tenants (
                        id, slug, name, status, storefront_published, timezone, currency,
                        provision_key, created_at, updated_at
                    )
                    VALUES (?, ?, ?, 'ACTIVE', false, 'Asia/Kolkata', 'INR', ?, now(), now())
                    """)) {
                ps.setObject(1, tenantId);
                ps.setString(2, slug);
                ps.setString(3, name);
                ps.setString(4, "prov-" + slug);
                ps.executeUpdate();
                conn.commit();
            }
        }
        return tenantId;
    }

    private UUID insertVersionedPlan(String code, int version, String status, boolean availableForNew, long maxProducts)
            throws Exception {
        UUID planId = UUID.randomUUID();
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO public.plans (
                        id, code, version, name, monthly_price_paise, currency, status,
                        billing_interval, trial_eligible, pricing_provisional,
                        available_for_new_subscriptions, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, 199900, 'INR', ?, 'MONTHLY', false, true, ?, now(), now())
                    """);
                    PreparedStatement ent = conn.prepareStatement("""
                            INSERT INTO public.entitlements (
                                id, plan_id, feature_code, limit_value, enabled, created_at, updated_at
                            )
                            VALUES (?, ?, 'max_products', ?, true, now(), now())
                            """)) {
                ps.setObject(1, planId);
                ps.setString(2, code);
                ps.setInt(3, version);
                ps.setString(4, code + " v" + version);
                ps.setString(5, status);
                ps.setBoolean(6, availableForNew);
                ps.executeUpdate();

                ent.setObject(1, UUID.randomUUID());
                ent.setObject(2, planId);
                ent.setLong(3, maxProducts);
                ent.executeUpdate();
                conn.commit();
            }
        }
        return planId;
    }

    private void updatePlanStatus(UUID planId, String status) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps =
                    conn.prepareStatement("UPDATE public.plans SET status = ?, updated_at = now() WHERE id = ?")) {
                ps.setString(1, status);
                ps.setObject(2, planId);
                assertThat(ps.executeUpdate()).isEqualTo(1);
                conn.commit();
            }
        }
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.FORBIDDEN);
    }

    private static void assertPlanLimitReached(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.PLAN_LIMIT_REACHED);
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
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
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

    private static byte[] decodeBase32(String encoded) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0;
        int bitsLeft = 0;
        for (int i = 0; i < encoded.length(); i++) {
            int val = alphabet.indexOf(Character.toUpperCase(encoded.charAt(i)));
            if (val < 0) {
                continue;
            }
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                bitsLeft -= 8;
                out.write((buffer >> bitsLeft) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    private UUID queryOwnerUserId(String email) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement ps =
                        conn.prepareStatement("SELECT id FROM public.merchant_users WHERE normalized_email = ?")) {
            ps.setString(1, email.toLowerCase(java.util.Locale.ROOT));
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static String suffix() {
        return "e1" + SEQ.incrementAndGet() + UUID.randomUUID().toString().substring(0, 6);
    }
}
