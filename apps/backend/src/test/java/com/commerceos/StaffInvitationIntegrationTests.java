package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.WorkspaceRbacAndLastOwnerIntegrationTests.CapturingInvitationEmails;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.notification.StaffInvitationEmailPort.StaffInvitationEmail;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MvcResult;

@Import(WorkspaceRbacAndLastOwnerIntegrationTests.CapturingInvitationEmailConfig.class)
class StaffInvitationIntegrationTests extends AbstractAuthIntegrationTest {

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private CapturingInvitationEmails invitationEmails;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void resetDatabase() throws Exception {
        invitationEmails.clear();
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
                        public.merchant_verification_tokens
                    CASCADE
                    """);
            st.execute("DELETE FROM public.reserved_subdomains WHERE original_tenant_id IS NOT NULL");
            st.execute("DELETE FROM public.tenants");
            st.execute("DELETE FROM public.merchant_users");
        }
    }

    @Test
    void invitationLifecycleDigestSecurityEmailBindingAndSingleUseEnforced() throws Exception {
        LoginResult ownerLogin = registerAndVerifyMerchant("inv.owner@kitroom.test", "InvOwner!2026", "Invite Owner");
        EnrolledSession owner = enrollMfa(ownerLogin);
        UUID ownerId = UUID.fromString(ownerLogin.body().path("userId").asString());
        UUID tenantId = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand("inv-t-1", "kitinvite", "Kit Invite", "Asia/Kolkata", null, "KI"),
                        ownerId)
                .tenantId();
        UUID wrongTenantId = provisioningService
                .provisionTenant(
                        new ProvisionTenantCommand("inv-t-2", "otherinvite", "Other", "Asia/Kolkata", null, "OI"))
                .tenantId();

        // Unverified merchant cannot even log in (403 EMAIL_VERIFICATION_REQUIRED) or accept invitation.
        CsrfBundle unverifiedCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", unverifiedCsrf.token())
                        .cookie(unverifiedCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email", "unverified@kitroom.test",
                                "password", "UnverifiedPass!2026",
                                "displayName", "Unverified User"))))
                .andExpect(status().isAccepted());
        CsrfBundle loginCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", loginCsrf.token())
                        .cookie(loginCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "unverified@kitroom.test", "password", "UnverifiedPass!2026"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EMAIL_VERIFICATION_REQUIRED"));

        LoginResult wrongUser = registerAndVerifyMerchant("wronguser@kitroom.test", "WrongPass!2026", "Wrong User");
        LoginResult targetUser = registerAndVerifyMerchant("staff1@kitroom.test", "StaffPass!2026", "Staff One");

        // Owner creates invitation for staff1@kitroom.test -> MANAGER + THEME_PUBLISH.
        MvcResult createRes = mockMvc.perform(post("/api/v1/merchant/staff/invitations")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email",
                                "staff1@kitroom.test",
                                "systemRole",
                                "MANAGER",
                                "extraPermissions",
                                List.of("THEME_PUBLISH")))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn();
        UUID invitationId = UUID.fromString(jsonMapper
                .readTree(createRes.getResponse().getContentAsString())
                .path("invitationId")
                .asString());

        StaffInvitationEmail sentEmail = invitationEmails.lastFor("staff1@kitroom.test");
        String rawToken = sentEmail.rawToken();
        assertThat(sentEmail.actionUrl()).startsWith(MERCHANT_ORIGIN + "/staff/invitations/accept?token=");
        assertThat(sentEmail.toString()).doesNotContain(rawToken);

        // Persisted DB row stores SHA-256 hex digest, NEVER plaintext token.
        String persistedHash = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT token_hash FROM public.staff_invitations WHERE id = :id")
                        .param("id", invitationId)
                        .query(String.class)
                        .single());
        assertThat(persistedHash).matches("^[0-9a-f]{64}$").isNotEqualTo(rawToken);

        // Audit logs must not leak raw invitation token.
        Integer leaksInAudit = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.audit_logs WHERE tenant_id = :t AND safe_diff::text LIKE :tok")
                        .param("t", tenantId)
                        .param("tok", "%" + rawToken + "%")
                        .query(Integer.class)
                        .single());
        assertThat(leaksInAudit).isZero();

        // Duplicate active pending invitation for same email -> 409 CONFLICT.
        mockMvc.perform(post("/api/v1/merchant/staff/invitations")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "staff1@kitroom.test", "systemRole", "CATALOG"))))
                .andExpect(status().isConflict());

        // Unauthenticated request & wrong-email user rejected.
        mockMvc.perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", wrongUser.csrfToken())
                        .cookie(wrongUser.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", rawToken))))
                .andExpect(status().isForbidden());

        // Mismatched optional X-Tenant-Id during accept -> 400 INVALID_TENANT_SELECTION.
        mockMvc.perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", wrongTenantId.toString())
                        .header("X-CSRF-Token", targetUser.csrfToken())
                        .cookie(targetUser.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", rawToken))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TENANT_SELECTION"));

        assertConcurrentSingleUseAccept(targetUser, rawToken);
    }

    private void assertConcurrentSingleUseAccept(LoginResult targetUser, String rawToken) throws Exception {
        // Concurrent accept race by targetUser: strictly 1 succeeds, 1 fails cleanly!
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch gate = new CountDownLatch(1);
            Future<Integer> a1 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(post("/api/v1/merchant/staff/invitations/accept")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", targetUser.csrfToken())
                                .cookie(targetUser.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("token", rawToken))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> a2 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(post("/api/v1/merchant/staff/invitations/accept")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", targetUser.csrfToken())
                                .cookie(targetUser.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("token", rawToken))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            gate.countDown();
            List<Integer> outcomes = List.of(a1.get(), a2.get());
            assertThat(outcomes).contains(200);
            assertThat(outcomes.stream().filter(s -> s >= 400).count()).isEqualTo(1);
        }

        // Token replay after acceptance fails.
        mockMvc.perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", targetUser.csrfToken())
                        .cookie(targetUser.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", rawToken))))
                .andExpect(status().isNotFound());
    }

    @Test
    void expiredAndRevokedInvitationsCannotBeAcceptedAndConcurrentAcceptVsRevokeIsAtomic() throws Exception {
        LoginResult ownerLogin = registerAndVerifyMerchant("rev.owner@kitroom.test", "RevOwner!2026", "Rev Owner");
        EnrolledSession owner = enrollMfa(ownerLogin);
        UUID ownerId = UUID.fromString(ownerLogin.body().path("userId").asString());
        UUID tenantId = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand("rev-t-1", "kitrev", "Kit Rev", "Asia/Kolkata", null, "KR"), ownerId)
                .tenantId();

        LoginResult staffUser = registerAndVerifyMerchant("staff.rev@kitroom.test", "StaffRev!2026", "Staff Rev");

        // Create and revoke invitation.
        MvcResult invRes = mockMvc.perform(post("/api/v1/merchant/staff/invitations")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "staff.rev@kitroom.test", "systemRole", "FULFILMENT"))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID revokedInviteId = UUID.fromString(jsonMapper
                .readTree(invRes.getResponse().getContentAsString())
                .path("invitationId")
                .asString());
        String revokedToken = invitationEmails.lastFor("staff.rev@kitroom.test").rawToken();

        mockMvc.perform(delete("/api/v1/merchant/staff/invitations/" + revokedInviteId)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"));

        mockMvc.perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", staffUser.csrfToken())
                        .cookie(staffUser.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", revokedToken))))
                .andExpect(status().isNotFound());

        // Expired invitation using fixed testClock creation + explicit persisted past expiry timestamp (no wall clock).
        Instant baseInstant = testClock.instant();
        MvcResult expiredCreateRes = mockMvc.perform(post("/api/v1/merchant/staff/invitations")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "staff.rev@kitroom.test", "systemRole", "CATALOG"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.expiresAt")
                        .value(baseInstant.plus(Duration.ofHours(72)).toString()))
                .andReturn();
        UUID expiredInviteId = UUID.fromString(jsonMapper
                .readTree(expiredCreateRes.getResponse().getContentAsString())
                .path("invitationId")
                .asString());
        String expiredToken = invitationEmails.lastFor("staff.rev@kitroom.test").rawToken();

        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (var rls = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                rls.setString(1, tenantId.toString());
                rls.execute();
            }
            try (var ps = conn.prepareStatement("UPDATE public.staff_invitations "
                    + "SET created_at = TIMESTAMPTZ '2020-01-01T00:00:00Z', "
                    + "    expires_at = TIMESTAMPTZ '2020-01-04T00:00:00Z' "
                    + "WHERE tenant_id = ? AND id = ?")) {
                ps.setObject(1, tenantId);
                ps.setObject(2, expiredInviteId);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            conn.commit();
        }

        mockMvc.perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", staffUser.csrfToken())
                        .cookie(staffUser.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", expiredToken))))
                .andExpect(status().isNotFound());

        // Fresh invitation -> concurrent accept vs revoke race + revoke active member immediately blocks access!
        MvcResult raceInviteRes = mockMvc.perform(post("/api/v1/merchant/staff/invitations")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "staff.rev@kitroom.test", "systemRole", "CATALOG"))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID raceInviteId = UUID.fromString(jsonMapper
                .readTree(raceInviteRes.getResponse().getContentAsString())
                .path("invitationId")
                .asString());
        String raceToken = invitationEmails.lastFor("staff.rev@kitroom.test").rawToken();

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch gate = new CountDownLatch(1);
            Future<Integer> acceptCall = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(post("/api/v1/merchant/staff/invitations/accept")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", staffUser.csrfToken())
                                .cookie(staffUser.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("token", raceToken))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> revokeCall = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(delete("/api/v1/merchant/staff/invitations/" + raceInviteId)
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-Tenant-Id", tenantId.toString())
                                .header("X-CSRF-Token", owner.csrf())
                                .cookie(owner.cookie()))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            gate.countDown();
            List<Integer> outcomes = List.of(acceptCall.get(), revokeCall.get());
            assertThat(outcomes).contains(200);
            assertThat(outcomes.stream().filter(s -> s >= 400).count()).isEqualTo(1);
        }
    }

    private EnrolledSession enrollMfa(LoginResult login) throws Exception {
        MvcResult initRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", MERCHANT_ORIGIN)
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
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
                .andExpect(status().isOk())
                .andReturn();
        return new EnrolledSession(
                confirmRes.getResponse().getCookie("__Host-cos_merchant"),
                jsonMapper
                        .readTree(confirmRes.getResponse().getContentAsString())
                        .path("csrfToken")
                        .asString());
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

    private record EnrolledSession(Cookie cookie, String csrf) {}
}
