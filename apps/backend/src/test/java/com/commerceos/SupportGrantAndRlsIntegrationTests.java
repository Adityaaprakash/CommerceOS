package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.application.PlatformAdminProvisioner;
import com.commerceos.platformops.application.SupportGrantGuard;
import com.commerceos.platformops.application.SupportScope;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.persistence.RbacJdbcRepository;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

class SupportGrantAndRlsIntegrationTests extends AbstractAuthIntegrationTest {

    @Autowired
    private PlatformAdminProvisioner platformAdminProvisioner;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private SupportGrantGuard supportGrantGuard;

    @Autowired
    private RbacJdbcRepository rbacRepository;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void resetDatabase() throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                Statement st = conn.createStatement()) {
            st.execute("""
                    TRUNCATE TABLE
                        public.page_sections,
                        public.pages,
                        public.themes,
                        public.audit_logs,
                        public.platform_audit_logs,
                        public.outbox_events,
                        public.platform_outbox_events,
                        public.staff_invitations,
                        public.memberships,
                        public.support_grants,
                        public.tenant_settings,
                        public.onboarding_states,
                        public.tenant_domains,
                        public.platform_idempotency_records,
                        public.shopper_sessions,
                        public.shopper_verification_tokens,
                        public.shopper_identities,
                        public.merchant_sessions,
                        public.merchant_mfa_factors,
                        public.merchant_verification_tokens,
                        public.platform_sessions,
                        public.platform_mfa_factors
                    CASCADE
                    """);
            st.execute("DELETE FROM public.reserved_subdomains WHERE original_tenant_id IS NOT NULL");
            st.execute("DELETE FROM public.tenants");
            st.execute("DELETE FROM public.merchant_users");
            st.execute("DELETE FROM public.platform_users");
        }
    }

    @Test
    void supportGrantDualControlFourEyesStepUpScopeGuardAndDualAuditsWorkEndToEnd() throws Exception {
        UUID tenantA = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "sg-tenant-a", "kitsupport", "Kit Support", "Asia/Kolkata", null, "KS"))
                .tenantId();
        UUID tenantB = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "sg-tenant-b", "loomsupport", "Loom Support", "Asia/Kolkata", null, "LS"))
                .tenantId();

        PlatformSession ops1 = provisionAndEnrollPlatform("ops1@commerceos.test", "Ops1Strong!2026", "Ops 1");
        PlatformSession ops2 = provisionAndEnrollPlatform("ops2@commerceos.test", "Ops2Strong!2026", "Ops 2");

        // Merchant cannot touch platform support-grant endpoints (403 AUDIENCE_MISMATCH).
        LoginResult merchant = registerAndVerifyMerchant("merch.sg@kitroom.test", "MerchSg!2026", "Merch SG");
        mockMvc.perform(get("/api/v1/platform/support-grants")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(merchant.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        assertInvalidGrantInputsRejected(ops1, tenantA);

        // Valid request -> 201 PENDING_APPROVAL.
        MvcResult createdRes = mockMvc.perform(post("/api/v1/platform/support-grants")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops1.csrf())
                        .cookie(ops1.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "operatorId",
                                ops1.userId().toString(),
                                "targetTenantId",
                                tenantA.toString(),
                                "ticketRef",
                                "INC-2026",
                                "reason",
                                "Inspect tenant onboarding settings",
                                "scopes",
                                List.of("SUPPORT_TENANT_READ", "SUPPORT_AUDIT_READ"),
                                "durationMinutes",
                                30))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))
                .andReturn();
        UUID grantId = UUID.fromString(jsonMapper
                .readTree(createdRes.getResponse().getContentAsString())
                .path("grantId")
                .asString());

        AuthenticatedActor ops1Actor = ops1.toActor(testClock.instant());
        AuthenticatedActor ops2Actor = ops2.toActor(testClock.instant());

        // Execution fails closed while PENDING_APPROVAL.
        assertThatThrownBy(() -> supportGrantGuard.executeWithSupportGrant(
                        ops1Actor,
                        grantId,
                        tenantA,
                        SupportScope.SUPPORT_TENANT_READ,
                        "SUPPORT_READ_SETTINGS",
                        "tenant_settings:" + tenantA,
                        () -> "should-not-run"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.SUPPORT_GRANT_INVALID);

        // Self-approval by requester/operator (ops1) is rejected (403 FORBIDDEN).
        mockMvc.perform(post("/api/v1/platform/support-grants/" + grantId + "/approve")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops1.csrf())
                        .cookie(ops1.cookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // Distinct operator 2 must also have fresh step-up MFA (< 10m): expire step-up then verify
        // MFA_STEP_UP_REQUIRED.
        testClock.advance(Duration.ofMinutes(11));
        mockMvc.perform(post("/api/v1/platform/support-grants/" + grantId + "/approve")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops2.csrf())
                        .cookie(ops2.cookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        // Ops 2 refreshes step-up, then approves!
        PlatformSession ops2SteppedUp = stepUpPlatform(ops2);
        mockMvc.perform(post("/api/v1/platform/support-grants/" + grantId + "/approve")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops2SteppedUp.csrf())
                        .cookie(ops2SteppedUp.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.approvedBy").value(ops2.userId().toString()));

        // Ops 1 refreshes step-up and tests SupportGrantGuard checks.
        PlatformSession ops1SteppedUp = stepUpPlatform(ops1);
        AuthenticatedActor ops1Fresh = ops1SteppedUp.toActor(testClock.instant());

        assertNegativeGuardScenarios(ops1Fresh, ops2SteppedUp.toActor(testClock.instant()), grantId, tenantA, tenantB);

        // Authorized operator, tenant, scope, fresh grant & step-up -> binds RLS tenant and writes correlated audits!
        String legalName = supportGrantGuard.executeWithSupportGrant(
                ops1Fresh,
                grantId,
                tenantA,
                SupportScope.SUPPORT_TENANT_READ,
                "SUPPORT_READ_SETTINGS",
                "tenant_settings:" + tenantA,
                () -> jdbcClient
                        .sql("SELECT legal_name FROM public.tenant_settings WHERE tenant_id = :t")
                        .param("t", tenantA)
                        .query(String.class)
                        .single());
        assertThat(legalName).isEqualTo("KS");

        Integer correlatedTenantAudits = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA,
                () -> jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.audit_logs WHERE tenant_id = :t AND support_grant_id = :g AND action = 'SUPPORT_READ_SETTINGS' AND result = 'SUCCESS'")
                        .param("t", tenantA)
                        .param("g", grantId)
                        .query(Integer.class)
                        .single());
        assertThat(correlatedTenantAudits).isEqualTo(1);

        Integer platformAudits = jdbcClient
                .sql(
                        "SELECT count(*) FROM public.platform_audit_logs WHERE target_tenant_id = :t AND action = 'SUPPORT_READ_SETTINGS' AND result = 'SUCCESS'")
                .param("t", tenantA)
                .query(Integer.class)
                .single();
        assertThat(platformAudits).isEqualTo(1);

        assertRevocationAndExpiryRejected(ops1SteppedUp, ops2SteppedUp, grantId, tenantA);
        assertCrossTenantAuditGrantFkRejected(grantId, tenantB);
    }

    private void assertCrossTenantAuditGrantFkRejected(UUID grantForTenantA, UUID tenantB) throws Exception {
        try (Connection appConn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_runtime", RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            try (PreparedStatement bind = appConn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                bind.setString(1, tenantB.toString());
                bind.execute();
            }
            assertThatThrownBy(() -> {
                        try (PreparedStatement insert = appConn.prepareStatement("""
                                INSERT INTO public.audit_logs (
                                    id, tenant_id, actor_id, actor_type, support_grant_id,
                                    action, resource, result, safe_diff, occurred_at, correlation_id
                                ) VALUES (
                                    ?, ?, 'ops-spoof', 'PLATFORM_USER', ?,
                                    'CROSS_GRANT', 'res', 'DENIED', '{}'::jsonb, now(), 'corr'
                                )
                                """)) {
                            insert.setObject(1, UUID.randomUUID());
                            insert.setObject(2, tenantB);
                            insert.setObject(3, grantForTenantA);
                            insert.executeUpdate();
                        }
                    })
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void assertInvalidGrantInputsRejected(PlatformSession ops1, UUID tenantA) throws Exception {
        for (String badScope : List.of("*", "ALL", "UNKNOWN_SCOPE")) {
            mockMvc.perform(post("/api/v1/platform/support-grants")
                            .header("Origin", PLATFORM_ORIGIN)
                            .header("X-CSRF-Token", ops1.csrf())
                            .cookie(ops1.cookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(jsonMapper.writeValueAsString(Map.of(
                                    "operatorId",
                                    ops1.userId().toString(),
                                    "targetTenantId",
                                    tenantA.toString(),
                                    "ticketRef",
                                    "INC-101",
                                    "reason",
                                    "Investigate webhook delivery",
                                    "scopes",
                                    List.of(badScope),
                                    "durationMinutes",
                                    30))))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.code").value("INVALID_SUPPORT_SCOPE"));
        }
        for (int badDuration : List.of(0, 61)) {
            mockMvc.perform(post("/api/v1/platform/support-grants")
                            .header("Origin", PLATFORM_ORIGIN)
                            .header("X-CSRF-Token", ops1.csrf())
                            .cookie(ops1.cookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(jsonMapper.writeValueAsString(Map.of(
                                    "operatorId",
                                    ops1.userId().toString(),
                                    "targetTenantId",
                                    tenantA.toString(),
                                    "ticketRef",
                                    "INC-102",
                                    "reason",
                                    "Investigate invalid lifetime",
                                    "scopes",
                                    List.of("SUPPORT_TENANT_READ"),
                                    "durationMinutes",
                                    badDuration))))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
    }

    private void assertNegativeGuardScenarios(
            AuthenticatedActor ops1Fresh, AuthenticatedActor ops2Fresh, UUID grantId, UUID tenantA, UUID tenantB) {
        // Wrong operator denied.
        assertThatThrownBy(() -> supportGrantGuard.executeWithSupportGrant(
                        ops2Fresh,
                        grantId,
                        tenantA,
                        SupportScope.SUPPORT_TENANT_READ,
                        "SUPPORT_READ_SETTINGS",
                        "tenant_settings:" + tenantA,
                        () -> "wrong-operator"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.SUPPORT_GRANT_INVALID);

        // Wrong tenant denied.
        assertThatThrownBy(() -> supportGrantGuard.executeWithSupportGrant(
                        ops1Fresh,
                        grantId,
                        tenantB,
                        SupportScope.SUPPORT_TENANT_READ,
                        "SUPPORT_READ_SETTINGS",
                        "tenant_settings:" + tenantB,
                        () -> "wrong-tenant"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.SUPPORT_GRANT_INVALID);

        // Missing scope denied.
        assertThatThrownBy(() -> supportGrantGuard.executeWithSupportGrant(
                        ops1Fresh,
                        grantId,
                        tenantA,
                        SupportScope.SUPPORT_OUTBOX_REPLAY,
                        "SUPPORT_REPLAY_OUTBOX",
                        "outbox:" + tenantA,
                        () -> "wrong-scope"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.SUPPORT_GRANT_INVALID);
    }

    private void assertRevocationAndExpiryRejected(
            PlatformSession ops1SteppedUp, PlatformSession ops2SteppedUp, UUID grantId, UUID tenantA) throws Exception {
        AuthenticatedActor ops1Fresh = ops1SteppedUp.toActor(testClock.instant());
        // Revocation immediately invalidates grant even before expiry.
        mockMvc.perform(post("/api/v1/platform/support-grants/" + grantId + "/revoke")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops2SteppedUp.csrf())
                        .cookie(ops2SteppedUp.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Incident resolved"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"));

        assertThatThrownBy(() -> supportGrantGuard.executeWithSupportGrant(
                        ops1Fresh,
                        grantId,
                        tenantA,
                        SupportScope.SUPPORT_TENANT_READ,
                        "SUPPORT_READ_SETTINGS",
                        "tenant_settings:" + tenantA,
                        () -> "revoked"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.SUPPORT_GRANT_INVALID);

        // Separate grant expiry check (5m grant -> advance 6m, keeping 15m platform session and 10m step-up active).
        MvcResult secondRes = mockMvc.perform(post("/api/v1/platform/support-grants")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops1SteppedUp.csrf())
                        .cookie(ops1SteppedUp.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "operatorId",
                                ops1SteppedUp.userId().toString(),
                                "targetTenantId",
                                tenantA.toString(),
                                "ticketRef",
                                "INC-2027",
                                "reason",
                                "Verify expiry enforcement",
                                "scopes",
                                List.of("SUPPORT_AUDIT_READ"),
                                "durationMinutes",
                                5))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID secondGrantId = UUID.fromString(jsonMapper
                .readTree(secondRes.getResponse().getContentAsString())
                .path("grantId")
                .asString());
        mockMvc.perform(post("/api/v1/platform/support-grants/" + secondGrantId + "/approve")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops2SteppedUp.csrf())
                        .cookie(ops2SteppedUp.cookie()))
                .andExpect(status().isOk());

        testClock.advance(Duration.ofMinutes(6));
        assertThatThrownBy(() -> supportGrantGuard.executeWithSupportGrant(
                        ops1SteppedUp.toActor(testClock.instant()),
                        secondGrantId,
                        tenantA,
                        SupportScope.SUPPORT_AUDIT_READ,
                        "SUPPORT_READ_AUDIT",
                        "audit:" + tenantA,
                        () -> "expired"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.SUPPORT_GRANT_INVALID);
    }

    @Test
    void forceRlsAndSecurityDefinerFunctionsIsolateMembershipsAndInvitationsAgainstAppRuntime() throws Exception {
        LoginResult merchA = registerAndVerifyMerchant("rls.a@kitroom.test", "RlsPassA!2026", "RLS A");
        UUID merchAId = UUID.fromString(merchA.body().path("userId").asString());
        UUID tenantA = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand("rls-a", "rlsalpha", "RLS Alpha", "Asia/Kolkata", null, "RA"),
                        merchAId)
                .tenantId();
        UUID tenantB = provisioningService
                .provisionTenant(new ProvisionTenantCommand("rls-b", "rlsbeta", "RLS Beta", "Asia/Kolkata", null, "RB"))
                .tenantId();

        // Direct app_runtime JDBC queries without app.tenant_id return zero rows and fail RLS INSERT checks.
        try (Connection appConn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_runtime", RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            try (PreparedStatement ps = appConn.prepareStatement("SELECT count(*) FROM public.memberships");
                    ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            // Binding Tenant B shows 0 memberships from Tenant A.
            try (PreparedStatement bind = appConn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                bind.setString(1, tenantB.toString());
                bind.execute();
            }
            try (PreparedStatement ps = appConn.prepareStatement("SELECT count(*) FROM public.memberships");
                    ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            // Writing a row for Tenant A while bound to Tenant B fails PostgreSQL RLS WITH CHECK.
            assertThatThrownBy(() -> {
                        try (PreparedStatement insert = appConn.prepareStatement("""
                                INSERT INTO public.memberships (
                                    id, tenant_id, merchant_user_id, system_role, extra_permissions, status,
                                    invited_by, revoked_by, revoked_at, version, created_at, updated_at
                                ) VALUES (?, ?, ?, 'CATALOG', ARRAY[]::text[], 'ACTIVE', ?, NULL, NULL, 1, now(), now())
                                """)) {
                            insert.setObject(1, UUID.randomUUID());
                            insert.setObject(2, tenantA);
                            insert.setObject(3, merchAId);
                            insert.setObject(4, merchAId);
                            insert.executeUpdate();
                        }
                    })
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Malicious caller search_path on SECURITY DEFINER list_merchant_memberships cannot hijack resolution.
            appConn.setAutoCommit(false);
            try (Statement st = appConn.createStatement()) {
                st.execute("SET LOCAL search_path = pg_catalog");
            }
            try (PreparedStatement fn =
                    appConn.prepareStatement("SELECT tenant_id, slug FROM public.list_merchant_memberships(?)")) {
                fn.setObject(1, merchAId);
                try (ResultSet rs = fn.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getObject("tenant_id", UUID.class)).isEqualTo(tenantA);
                    assertThat(rs.getString("slug")).isEqualTo("rlsalpha");
                    assertThat(rs.next()).isFalse();
                }
            }
            appConn.rollback();
        }
    }

    private PlatformSession provisionAndEnrollPlatform(String email, String password, String displayName)
            throws Exception {
        UUID userId = platformAdminProvisioner.provisionPlatformAdmin(email, password, displayName);
        LoginResult login = login(PLATFORM_ORIGIN, "__Host-cos_platform", email, password);
        MvcResult initRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        byte[] secret = decodeBase32(jsonMapper
                .readTree(initRes.getResponse().getContentAsString())
                .path("manualEntrySecret")
                .asString());
        String code = totpService.formatCodeForInstant(secret, testClock.instant());
        MvcResult confirmRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll/confirm")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
                .andExpect(status().isOk())
                .andReturn();
        return new PlatformSession(
                userId,
                confirmRes.getResponse().getCookie("__Host-cos_platform"),
                jsonMapper
                        .readTree(confirmRes.getResponse().getContentAsString())
                        .path("csrfToken")
                        .asString(),
                secret,
                testClock.instant());
    }

    private PlatformSession stepUpPlatform(PlatformSession current) throws Exception {
        String code = totpService.formatCodeForInstant(current.secret(), testClock.instant());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/mfa/step-up")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", current.csrf())
                        .cookie(current.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return new PlatformSession(
                current.userId(),
                res.getResponse().getCookie("__Host-cos_platform"),
                json.path("csrfToken").asString(),
                current.secret(),
                testClock.instant());
    }

    private static byte[] decodeBase32(String base32) {
        String clean = base32.replace("=", "").toUpperCase(java.util.Locale.ROOT);
        int buffer = 0;
        int bitsLeft = 0;
        byte[] out = new byte[(clean.length() * 5) / 8];
        int idx = 0;
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        for (int i = 0; i < clean.length(); i++) {
            int val = alphabet.indexOf(clean.charAt(i));
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out[idx++] = (byte) ((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out;
    }

    private record PlatformSession(
            UUID userId, Cookie cookie, String csrf, byte[] secret, java.time.Instant mfaVerifiedAt) {
        AuthenticatedActor toActor(java.time.Instant now) {
            return new AuthenticatedActor(
                    userId,
                    AuthAudience.PLATFORM,
                    AuthSessionState.AUTHENTICATED,
                    null,
                    UUID.randomUUID(),
                    mfaVerifiedAt,
                    true);
        }
    }
}
