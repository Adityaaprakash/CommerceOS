package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.orders.application.OrderPlacementPort;
import com.commerceos.payments.application.TestPaymentInitiationPort;
import com.commerceos.platformops.application.MerchantOnboardingDtos.PublishStorefrontRequest;
import com.commerceos.platformops.application.MerchantOnboardingDtos.StorefrontPublicationResponse;
import com.commerceos.platformops.application.MerchantOnboardingService;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import com.commerceos.tenancy.internal.security.TenantHostResolver;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Authoritative readiness, security, concurrency, rollback, entitlement fail-closed, and
 * {@link TenantHostResolver} publication boundary verification for Phase 10A.5.
 */
class StorefrontPublicationGateIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String READINESS_PATH = "/api/v1/merchant/onboarding/readiness";
    private static final String PUBLISH_PATH = "/api/v1/merchant/onboarding/publish";
    private static final String PASSWORD = "PublishOwnerPass#2026";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private MerchantAuthorizationGuard authorizationGuard;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private TenantDirectory tenantDirectory;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private OrderPlacementPort orderPlacementPort;

    @Autowired
    private InventoryReservationPort inventoryReservationPort;

    @Autowired
    private TestPaymentInitiationPort testPaymentPort;

    @Autowired
    private AuditRecorder auditRecorder;

    @Autowired
    private TenantHostResolver tenantHostResolver;

    @Autowired
    private com.commerceos.tenancy.application.TenantProvisioningService tenantProvisioningService;

    @Test
    void enforcesIncompleteForgedUnauthorizedStaleMfaAndCrossTenantGuards() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "pub-own-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "Pub Owner"));
        UUID tenantA = provisionUnpublishedTenant("puba-" + s, "Pub Store A", ownerEmail);
        UUID tenantB = provisionUnpublishedTenant("pubb-" + s, "Pub Store B", ownerEmail);
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(tenantB, ownerEmail, SystemRole.OWNER);
        String managerEmail = "pub-mgr-" + s + "@brand.test";
        LoginResult manager = enrollMfa(registerAndVerifyMerchant(managerEmail, PASSWORD, "Pub Manager"));
        addMembership(tenantA, managerEmail, SystemRole.MANAGER);

        // 10A5-01 & 10A5-02: Fresh unpublished tenant reports incomplete readiness
        mockMvc.perform(get(READINESS_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storefrontPublished").value(false))
                .andExpect(jsonPath("$.canPublishStorefront").value(false))
                .andExpect(jsonPath("$.publicationGateStatus").value("PREREQUISITES_INCOMPLETE"))
                .andExpect(jsonPath("$.publishBlockers").isArray());

        // 10A5-07: Forged client readiness flags rejected with 400 MALFORMED_REQUEST
        mockMvc.perform(post(PUBLISH_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", "pub-forged-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"allEngineeringChecksReady\":true,\"storefrontPublished\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));

        // 10A5-03: Incomplete onboarding prevents publication
        mockMvc.perform(post(PUBLISH_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", "pub-inc-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict());

        // 10A5-04: Unauthorized role (MANAGER) rejected 403
        mockMvc.perform(post(PUBLISH_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", manager.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", "pub-mgr-" + s)
                        .cookie(manager.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        // 10A5-06: Cross-tenant publication rejected 403
        String outsiderEmail = "pub-out-" + s + "@brand.test";
        LoginResult outsider = enrollMfa(registerAndVerifyMerchant(outsiderEmail, PASSWORD, "Outsider"));
        mockMvc.perform(post(PUBLISH_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", outsider.csrfToken())
                        .header("X-Tenant-Id", tenantB.toString())
                        .header("Idempotency-Key", "pub-idor-" + s)
                        .cookie(outsider.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        // 10A5-05: Stale MFA step-up rejected 403 MFA_STEP_UP_REQUIRED
        expireMfaStepUp(ownerEmail);
        mockMvc.perform(post(PUBLISH_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", "pub-stale-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        // 10A5-16: Unpublished storefront rejected by real TenantHostResolver
        assertUnpublishedHostDenied("puba-" + s + ".commerceos.test");
    }

    @Test
    void enforcesFailClosedEntitlementVerifiedTestEvidenceConcurrencyRollbackAndIsolation() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "pub-ok-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "Eligible Owner"));
        UUID tenantA = provisionUnpublishedTenant("pubok-" + s, "Eligible Store A", ownerEmail);
        UUID tenantB = provisionUnpublishedTenant("pubiso-" + s, "Isolated Store B", ownerEmail);
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(tenantB, ownerEmail, SystemRole.OWNER);
        UUID ownerId = queryUserId(ownerEmail);

        seedCompleteUnpublishedPrerequisites(tenantA, "SKU-PUBA-" + s.toUpperCase(java.util.Locale.ROOT), true);
        seedCompleteUnpublishedPrerequisites(tenantB, "SKU-PUBB-" + s.toUpperCase(java.util.Locale.ROOT), false);

        // 10A5-08 & 10A5-09: Unrelated tenant B has onboarding timestamp forged WITHOUT its own TEST order
        setForgedTestVerifiedTimestamp(tenantB);
        AuthenticatedActor actor = new AuthenticatedActor(
                ownerId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                testClock.instant(),
                true);

        // 10E.1: Active STARTER TRIALING + ready prerequisites now unlocks READY_TO_PUBLISH.
        mockMvc.perform(get(READINESS_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allEngineeringChecksReady").value(true))
                .andExpect(jsonPath("$.canPublishStorefront").value(true))
                .andExpect(jsonPath("$.publicationGateStatus").value("READY_TO_PUBLISH"));

        assertExpiredSubscriptionBlocksPublishAndRestoreTrial(tenantA, owner, s);

        // Isolated test-only allow-all entitlement stub verifies downstream failure-rollback and race paths.
        EntitlementChecker testOnlyAllow = new EntitlementChecker() {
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
        MerchantOnboardingService testPubService = new MerchantOnboardingService(
                authorizationGuard,
                tenantTxExecutor,
                tenantDirectory,
                testOnlyAllow,
                jdbcClient,
                jsonMapper,
                orderPlacementPort,
                inventoryReservationPort,
                testPaymentPort,
                auditRecorder,
                testClock);

        // 10A5-09: Tenant B cannot publish using forged timestamp / Tenant A's TEST order
        assertThatThrownBy(() -> testPubService.publishStorefront(
                        actor, tenantB, "pub-cross-test-" + s, new PublishStorefrontRequest()))
                .isInstanceOf(CommerceOsException.class)
                .hasMessageContaining("TEST_CHECKOUT_REQUIRED");

        // 10A5-15: Mid-TX audit failure rolls back storefront_published & published_at atomically
        MerchantOnboardingService failingAuditService = new MerchantOnboardingService(
                authorizationGuard,
                tenantTxExecutor,
                tenantDirectory,
                testOnlyAllow,
                jdbcClient,
                jsonMapper,
                orderPlacementPort,
                inventoryReservationPort,
                testPaymentPort,
                new AuditRecorder() {
                    @Override
                    public void recordTenant(com.commerceos.shared.audit.TenantAuditEntry entry) {
                        throw new IllegalStateException("Simulated audit failure");
                    }

                    @Override
                    public void recordPlatform(com.commerceos.shared.audit.PlatformAuditEntry entry) {}
                },
                testClock);
        assertThatThrownBy(() -> failingAuditService.publishStorefront(
                        actor, tenantA, "pub-rollback-" + s, new PublishStorefrontRequest()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(queryStorefrontPublished(tenantA)).isFalse();

        // 10A5-11 & 10A5-17: Concurrent publication produces exactly 1 fresh publish + 1 replay + 1 audit row
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<StorefrontPublicationResponse> f1 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return testPubService.publishStorefront(
                        actor, tenantA, "pub-race-1-" + s, new PublishStorefrontRequest());
            });
            Future<StorefrontPublicationResponse> f2 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return testPubService.publishStorefront(
                        actor, tenantA, "pub-race-2-" + s, new PublishStorefrontRequest());
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<StorefrontPublicationResponse> outcomes =
                    List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
            assertThat(outcomes).allMatch(StorefrontPublicationResponse::storefrontPublished);
            assertThat(outcomes.stream()
                            .filter(StorefrontPublicationResponse::idempotentReplay)
                            .count())
                    .isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }

        // 10A5-10 & 10A5-14: Duplicate publish is safe and exactly 1 STOREFRONT_PUBLISHED audit row exists
        StorefrontPublicationResponse replay =
                testPubService.publishStorefront(actor, tenantA, "pub-dup-" + s, new PublishStorefrontRequest());
        assertThat(replay.idempotentReplay()).isTrue();
        assertThat(queryPublishAuditCount(tenantA)).isEqualTo(1);

        // 10A5-18: Tenant A now resolves; Tenant B remains isolated and unpublished
        assertPublishedHostResolves("pubok-" + s + ".commerceos.test", tenantA);
        assertUnpublishedHostDenied("pubiso-" + s + ".commerceos.test");

        // 10A5-13: Ineligible RESTRICTED tenant rejected 409 INVALID_TRANSITION
        setTenantStatus(tenantB, "RESTRICTED");
        assertThatThrownBy(() -> testPubService.publishStorefront(
                        actor, tenantB, "pub-restr-" + s, new PublishStorefrontRequest()))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);
    }

    private UUID provisionUnpublishedTenant(String slug, String name, String ownerEmail) {
        return tenantProvisioningService
                .provisionTenant(
                        new ProvisionTenantCommand("pub-test-" + slug, slug, name, "Asia/Kolkata", ownerEmail, null))
                .tenantId();
    }

    private void addMembership(UUID tenantId, String email, SystemRole role) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement ins = conn.prepareStatement("""
                            INSERT INTO public.memberships (
                                id, tenant_id, merchant_user_id, system_role,
                                extra_permissions, status, version, created_at, updated_at
                            ) VALUES (
                                ?, ?, (SELECT id FROM public.merchant_users WHERE normalized_email = ?),
                                ?, ARRAY[]::text[], 'ACTIVE', 1, now(), now()
                            )
                            """)) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
                ins.setObject(1, UUID.randomUUID());
                ins.setObject(2, tenantId);
                ins.setString(3, email);
                ins.setString(4, role.name());
                ins.executeUpdate();
                conn.commit();
            }
        }
    }

    private void seedCompleteUnpublishedPrerequisites(UUID tenantId, String sku, boolean withTestOrder)
            throws Exception {
        UUID productId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        UUID locationId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID connId = UUID.randomUUID();
        Instant now = testClock.instant();
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
                try (PreparedStatement st = conn.prepareStatement("""
                        UPDATE public.tenant_settings
                        SET legal_name = 'Eligible Legal Pvt Ltd',
                            support_email = 'support@eligible.test',
                            grievance_officer_name = 'Officer Rao',
                            grievance_officer_contact = 'grievance@eligible.test',
                            gst_registration_type = 'UNREGISTERED'
                        WHERE tenant_id = ?
                        """)) {
                    st.setObject(1, tenantId);
                    st.executeUpdate();
                }
                try (PreparedStatement st = conn.prepareStatement("""
                        INSERT INTO public.products (
                            id, tenant_id, slug, title, description, status,
                            tax_class, hsn_code, country_of_origin, published_at,
                            version, created_at, updated_at
                        ) VALUES (
                            ?, ?, ?, 'Sample Tee', 'Sample description', 'PUBLISHED',
                            'STANDARD', '6109', 'IN', now(), 1, now(), now()
                        )
                        """)) {
                    st.setObject(1, productId);
                    st.setObject(2, tenantId);
                    st.setString(3, "sample-" + sku.toLowerCase(java.util.Locale.ROOT));
                    st.executeUpdate();
                }
                try (PreparedStatement st = conn.prepareStatement("""
                        INSERT INTO public.product_variants (
                            id, tenant_id, product_id, sku, option_signature,
                            price_paise, currency, active, weight_g, version,
                            created_at, updated_at
                        ) VALUES (?, ?, ?, ?, 'size=M', 99900, 'INR', true, 200, 1, now(), now())
                        """)) {
                    st.setObject(1, variantId);
                    st.setObject(2, tenantId);
                    st.setObject(3, productId);
                    st.setString(4, sku);
                    st.executeUpdate();
                }
                try (PreparedStatement st = conn.prepareStatement("""
                        INSERT INTO public.stock_locations (
                            id, tenant_id, code, name, address_line1, city,
                            state_code, postal_code, country_code, active,
                            version, created_at, updated_at
                        ) VALUES (
                            ?, ?, 'origin', 'Primary Warehouse', '10 MG Road',
                            'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now()
                        )
                        """)) {
                    st.setObject(1, locationId);
                    st.setObject(2, tenantId);
                    st.executeUpdate();
                }
                try (PreparedStatement st = conn.prepareStatement("""
                        INSERT INTO public.inventory_items (
                            id, tenant_id, variant_id, location_id, on_hand, reserved,
                            allocated, quarantine, threshold, version, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, 10, 0, 0, 0, 2, 1, now(), now())
                        """)) {
                    st.setObject(1, UUID.randomUUID());
                    st.setObject(2, tenantId);
                    st.setObject(3, variantId);
                    st.setObject(4, locationId);
                    st.executeUpdate();
                }
                try (PreparedStatement st = conn.prepareStatement("""
                        INSERT INTO public.shipping_zones (
                            id, tenant_id, name, active, postal_rules, method,
                            rate_rules, cod_rules, version, created_at, updated_at
                        ) VALUES (
                            ?, ?, 'KA Zone', true, '{"pins":["560001"]}'::jsonb, 'FLAT',
                            '{"flatChargePaise":5000}'::jsonb, '{}'::jsonb, 1, now(), now()
                        )
                        """)) {
                    st.setObject(1, UUID.randomUUID());
                    st.setObject(2, tenantId);
                    st.executeUpdate();
                }
                try (PreparedStatement st = conn.prepareStatement("""
                        INSERT INTO public.payment_connections (
                            id, tenant_id, connection_ref, provider, mode,
                            external_account_id, key_id_masked, encrypted_credentials,
                            encrypted_webhook_secret, encryption_key_id, credential_version,
                            status, validation_status, last_validated_at, created_at, updated_at
                        ) VALUES (
                            ?, ?, ?, 'RAZORPAY', 'TEST',
                            'acc_test_1', 'rzp_test_****', 'enc_cred_placeholder',
                            'enc_wh_placeholder', 'kek-v1', 1,
                            'ACTIVE', 'VERIFIED', ?, ?, ?
                        )
                        """)) {
                    st.setObject(1, connId);
                    st.setObject(2, tenantId);
                    st.setString(
                            3, "pconn_" + tenantId.toString().replace("-", "").substring(0, 12));
                    st.setObject(4, java.sql.Timestamp.from(now.minusSeconds(60)));
                    st.setObject(5, java.sql.Timestamp.from(now.minusSeconds(60)));
                    st.setObject(6, java.sql.Timestamp.from(now.minusSeconds(60)));
                    st.executeUpdate();
                }
                if (withTestOrder) {
                    insertTestOrderEvidence(conn, tenantId, orderId, connId, sku, now);
                }
                conn.commit();
            }
        }
    }

    private void insertTestOrderEvidence(
            Connection conn, UUID tenantId, UUID orderId, UUID connId, String sku, Instant now) throws Exception {
        String displayNum = "ORD-2026-" + String.format("%05d", Math.abs(orderId.hashCode()) % 90000 + 10000);
        try (PreparedStatement st = conn.prepareStatement("""
                INSERT INTO public.orders (
                    id, tenant_id, display_number, payment_method, is_test,
                    guest_access_hash, guest_access_expires_at, contact_snapshot, address_snapshot,
                    policy_snapshot, currency, subtotal_paise, discount_paise,
                    shipping_paise, shipping_discount_paise, cod_fee_paise,
                    taxable_paise, cgst_paise, sgst_paise, utgst_paise,
                    igst_paise, tax_paise, grand_total_paise, status,
                    version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, 'PREPAID', true,
                    repeat('a', 64), ?, '{}'::jsonb, '{}'::jsonb,
                    '{}'::jsonb, 'INR', 99900, 0,
                    5000, 0, 0,
                    104900, 0, 0, 0,
                    0, 0, 104900, 'PENDING_PAYMENT',
                    1, ?, ?
                )
                """)) {
            st.setObject(1, orderId);
            st.setObject(2, tenantId);
            st.setString(3, displayNum);
            st.setObject(4, java.sql.Timestamp.from(now.plusSeconds(86400)));
            st.setObject(5, java.sql.Timestamp.from(now));
            st.setObject(6, java.sql.Timestamp.from(now));
            st.executeUpdate();
        }
        try (PreparedStatement st = conn.prepareStatement("""
                INSERT INTO public.payment_attempts (
                    id, tenant_id, order_id, connection_id, connection_ref,
                    credential_version, provider, mode, expected_external_account_id,
                    attempt_number, local_operation_key, request_hash, state,
                    expected_amount_paise, currency, expires_at, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, ?,
                    1, 'RAZORPAY', 'TEST', 'acc_test_1',
                    1, 'testopkey123', repeat('b', 64), 'PENDING',
                    104900, 'INR', ?, ?, ?
                )
                """)) {
            st.setObject(1, UUID.randomUUID());
            st.setObject(2, tenantId);
            st.setObject(3, orderId);
            st.setObject(4, connId);
            st.setString(5, "pconn_" + tenantId.toString().replace("-", "").substring(0, 12));
            st.setObject(6, java.sql.Timestamp.from(now.plusSeconds(900)));
            st.setObject(7, java.sql.Timestamp.from(now));
            st.setObject(8, java.sql.Timestamp.from(now));
            st.executeUpdate();
        }
        try (PreparedStatement st = conn.prepareStatement("""
                UPDATE public.onboarding_states
                SET test_checkout_verified_at = ?, updated_at = ?
                WHERE tenant_id = ?
                """)) {
            st.setObject(1, java.sql.Timestamp.from(now));
            st.setObject(2, java.sql.Timestamp.from(now));
            st.setObject(3, tenantId);
            st.executeUpdate();
        }
    }

    private void setForgedTestVerifiedTimestamp(UUID tenantId) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement st = conn.prepareStatement(
                            "UPDATE public.onboarding_states SET test_checkout_verified_at = now() WHERE tenant_id = ?")) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
                st.setObject(1, tenantId);
                st.executeUpdate();
                conn.commit();
            }
        }
    }

    private void expireMfaStepUp(String email) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement st = conn.prepareStatement("""
                        UPDATE public.merchant_sessions
                        SET mfa_verified_at = now() - interval '20 minutes'
                        WHERE merchant_user_id = (SELECT id FROM public.merchant_users WHERE normalized_email = ?)
                        """)) {
            st.setString(1, email);
            st.executeUpdate();
        }
    }

    private void setTenantStatus(UUID tenantId, String status) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement st = conn.prepareStatement("UPDATE public.tenants SET status = ? WHERE id = ?")) {
            st.setString(1, status);
            st.setObject(2, tenantId);
            st.executeUpdate();
        }
    }

    private UUID queryUserId(String email) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement st =
                        conn.prepareStatement("SELECT id FROM public.merchant_users WHERE normalized_email = ?")) {
            st.setString(1, email);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private boolean queryStorefrontPublished(UUID tenantId) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement st =
                        conn.prepareStatement("SELECT storefront_published FROM public.tenants WHERE id = ?")) {
            st.setObject(1, tenantId);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private int queryPublishAuditCount(UUID tenantId) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement st = conn.prepareStatement(
                            "SELECT count(*) FROM public.audit_logs WHERE tenant_id = ? AND action = 'STOREFRONT_PUBLISHED'")) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
                st.setObject(1, tenantId);
                try (ResultSet rs = st.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        }
    }

    private MockHttpServletRequest signedStorefrontReq(String host) {
        long ts = testClock.instant().getEpochSecond();
        String sig = InternalHostSignatureVerifier.signHex(
                INTERNAL_HMAC_KEY_B64, "GET", "/api/v1/storefront/config", ts, host);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/storefront/config");
        req.addHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, host);
        req.addHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts));
        req.addHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig);
        return req;
    }

    private void assertUnpublishedHostDenied(String host) {
        assertThatThrownBy(() -> tenantHostResolver.resolveTrustedStorefrontTenant(signedStorefrontReq(host)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED);
    }

    private void assertPublishedHostResolves(String host, UUID expectedTenantId) {
        var resolved = tenantHostResolver.resolveTrustedStorefrontTenant(signedStorefrontReq(host));
        assertThat(resolved).isPresent();
        assertThat(resolved.get().tenantId()).isEqualTo(expectedTenantId);
        assertThat(resolved.get().storefrontPublished()).isTrue();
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

    private void assertExpiredSubscriptionBlocksPublishAndRestoreTrial(UUID tenantA, LoginResult owner, String s)
            throws Exception {
        updateSubscriptionStateRaw(tenantA, "EXPIRED", true);
        mockMvc.perform(get(READINESS_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allEngineeringChecksReady").value(true))
                .andExpect(jsonPath("$.canPublishStorefront").value(false))
                .andExpect(jsonPath("$.publicationGateStatus").value("SUBSCRIPTION_ENTITLEMENT_REQUIRED"));

        mockMvc.perform(post(PUBLISH_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", "pub-fc-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        updateSubscriptionStateRaw(tenantA, "TRIALING", false);
    }

    private void updateSubscriptionStateRaw(UUID tenantId, String state, boolean setExpiredAt) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement upd = conn.prepareStatement("""
                            UPDATE public.subscriptions
                            SET state = ?, expired_at = CASE WHEN ? THEN now() ELSE NULL END
                            WHERE tenant_id = ?
                            """)) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                upd.setString(1, state);
                upd.setBoolean(2, setExpiredAt);
                upd.setObject(3, tenantId);
                assertThat(upd.executeUpdate()).isEqualTo(1);
                conn.commit();
            }
        }
    }

    private static String uniqueSuffix() {
        return SEQ.incrementAndGet() + Long.toString(System.nanoTime() & 0xfffff, 36);
    }
}
