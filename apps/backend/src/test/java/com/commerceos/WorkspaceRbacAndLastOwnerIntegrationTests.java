package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.application.PlatformAdminProvisioner;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.notification.StaffInvitationEmailPort;
import com.commerceos.tenancy.internal.persistence.RbacJdbcRepository;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@Import(WorkspaceRbacAndLastOwnerIntegrationTests.CapturingInvitationEmailConfig.class)
class WorkspaceRbacAndLastOwnerIntegrationTests extends AbstractAuthIntegrationTest {

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private PlatformAdminProvisioner platformAdminProvisioner;

    @Autowired
    private CapturingInvitationEmails invitationEmails;

    @Autowired
    private RbacJdbcRepository rbacRepository;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void resetWorkspaceTables() throws Exception {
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
    void multiTenantWorkspaceDiscoveryCrossRoleIsolationAndConcurrentTabsEnforced() throws Exception {
        // Provision two stores and two verified merchant accounts.
        LoginResult aliceLogin = registerAndVerifyMerchant("alice@kitroom.test", "AliceStrong!2026", "Alice");
        MfaSession alice = enrollMfa(aliceLogin);

        LoginResult bobLogin = registerAndVerifyMerchant("bob@loomcraft.test", "BobStrong!2026", "Bob");
        MfaSession bob = enrollMfa(bobLogin);

        UUID aliceId = UUID.fromString(aliceLogin.body().path("userId").asString());
        UUID bobId = UUID.fromString(bobLogin.body().path("userId").asString());

        UUID kitroomId = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand(
                                "kit-key-1", "kitroom", "Kitroom", "Asia/Kolkata", null, "Kitroom Pvt"),
                        aliceId)
                .tenantId();
        UUID loomcraftId = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand(
                                "loom-key-1", "loomcraft", "Loomcraft", "Asia/Kolkata", null, "Loomcraft Pvt"),
                        bobId)
                .tenantId();
        UUID thirdTenantId = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "third-key-1", "thirdcraft", "Thirdcraft", "Asia/Kolkata", null, "Third"))
                .tenantId();

        // Bob invites Alice to Loomcraft as CATALOG.
        inviteAndAccept(bob, loomcraftId, alice, "alice@kitroom.test", SystemRole.CATALOG, List.of());

        // Alice sees kitroom (OWNER) and loomcraft (CATALOG), never thirdcraft.
        MvcResult wsRes = mockMvc.perform(get("/api/v1/auth/workspaces")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(alice.cookie()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")))
                .andReturn();
        JsonNode workspaces =
                jsonMapper.readTree(wsRes.getResponse().getContentAsString()).path("workspaces");
        assertThat(workspaces).hasSize(2);
        Map<String, String> roleBySlug = new java.util.HashMap<>();
        for (JsonNode ws : workspaces) {
            roleBySlug.put(ws.path("slug").asString(), ws.path("systemRole").asString());
        }
        assertThat(roleBySlug).containsEntry("kitroom", "OWNER").containsEntry("loomcraft", "CATALOG");

        // Concurrent multi-tab requests with Alice's single cookie across kitroom (200) and loomcraft (403
        // STAFF_ADMIN).
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            CountDownLatch gate = new CountDownLatch(1);
            Future<Integer> kitTab1 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(get("/api/v1/merchant/staff")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-Tenant-Id", kitroomId.toString())
                                .cookie(alice.cookie()))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> loomTab2 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(get("/api/v1/merchant/staff")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-Tenant-Id", loomcraftId.toString())
                                .cookie(alice.cookie()))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> thirdTab3 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(get("/api/v1/merchant/staff")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-Tenant-Id", thirdTenantId.toString())
                                .cookie(alice.cookie()))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            gate.countDown();
            assertThat(kitTab1.get()).isEqualTo(200);
            assertThat(loomTab2.get()).isEqualTo(403);
            assertThat(thirdTab3.get()).isEqualTo(403);
        }

        // Header validation & audience checks.
        mockMvc.perform(get("/api/v1/merchant/staff")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(alice.cookie()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_SELECTION_REQUIRED"));

        mockMvc.perform(get("/api/v1/merchant/staff")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", "not-a-uuid")
                        .cookie(alice.cookie()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TENANT_SELECTION"));

        mockMvc.perform(get("/api/v1/merchant/staff")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .header("X-Tenant-Id", loomcraftId.toString())
                        .cookie(alice.cookie()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TENANT_SELECTION"));

        // Platform user cannot access merchant staff API or merchant workspaces (both return 403 AUDIENCE_MISMATCH).
        String opsEmail = "ops.tenant@commerceos.test";
        platformAdminProvisioner.provisionPlatformAdmin(opsEmail, "PlatformPass!2026", "Ops");
        LoginResult opsChallenge = login(PLATFORM_ORIGIN, "__Host-cos_platform", opsEmail, "PlatformPass!2026");
        mockMvc.perform(get("/api/v1/merchant/staff")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .cookie(opsChallenge.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));
        mockMvc.perform(get("/api/v1/auth/workspaces")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(opsChallenge.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));
    }

    @Test
    void concurrentLastOwnerProtectionIfMatchAndLifecycleTransitionsAreFailClosed() throws Exception {
        LoginResult owner1Login = registerAndVerifyMerchant("owner1@kitroom.test", "Owner1Pass!2026", "Owner 1");
        MfaSession owner1 = enrollMfa(owner1Login);
        LoginResult owner2Login = registerAndVerifyMerchant("owner2@kitroom.test", "Owner2Pass!2026", "Owner 2");
        MfaSession owner2 = enrollMfa(owner2Login);

        UUID owner1Id = UUID.fromString(owner1Login.body().path("userId").asString());
        UUID kitroomId = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand("last-owner-key", "kitlast", "Kit Last", "Asia/Kolkata", null, "KL"),
                        owner1Id)
                .tenantId();

        // Owner 1 is sole owner -> fetch membership ID & ETag version.
        JsonNode staffList = readStaff(owner1.cookie(), kitroomId);
        UUID owner1MembershipId =
                UUID.fromString(staffList.get(0).path("membershipId").asString());
        long version = staffList.get(0).path("version").asLong();

        // Missing or wrong If-Match -> 412 PRECONDITION_FAILED.
        mockMvc.perform(patch("/api/v1/merchant/staff/" + owner1MembershipId)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .header("X-CSRF-Token", owner1.csrf())
                        .cookie(owner1.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("systemRole", "MANAGER"))))
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"));

        mockMvc.perform(patch("/api/v1/merchant/staff/" + owner1MembershipId)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .header("X-CSRF-Token", owner1.csrf())
                        .header("If-Match", "\"99\"")
                        .cookie(owner1.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("systemRole", "MANAGER"))))
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"));

        // Demoting or revoking sole owner -> 409 LAST_OWNER_CONFLICT.
        mockMvc.perform(patch("/api/v1/merchant/staff/" + owner1MembershipId)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .header("X-CSRF-Token", owner1.csrf())
                        .header("If-Match", "\"" + version + "\"")
                        .cookie(owner1.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("systemRole", "MANAGER"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LAST_OWNER_CONFLICT"));

        mockMvc.perform(delete("/api/v1/merchant/staff/" + owner1MembershipId)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .header("X-CSRF-Token", owner1.csrf())
                        .cookie(owner1.cookie()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LAST_OWNER_CONFLICT"));

        // Add owner2 as a second OWNER. Now race concurrent demotions against BOTH owners -> strictly [200, 409]!
        inviteAndAccept(owner1, kitroomId, owner2, "owner2@kitroom.test", SystemRole.OWNER, List.of());
        JsonNode twoOwners = readStaff(owner1.cookie(), kitroomId);
        UUID owner2MembershipId = null;
        long owner2Version = 1;
        for (JsonNode m : twoOwners) {
            UUID mid = UUID.fromString(m.path("membershipId").asString());
            if (!mid.equals(owner1MembershipId)) {
                owner2MembershipId = mid;
                owner2Version = m.path("version").asLong();
            }
        }
        assertThat(owner2MembershipId).isNotNull();
        UUID finalOwner2MembershipId = owner2MembershipId;
        long finalOwner2Version = owner2Version;

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch gate = new CountDownLatch(1);
            Future<Integer> demote1 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(patch("/api/v1/merchant/staff/" + owner1MembershipId)
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-Tenant-Id", kitroomId.toString())
                                .header("X-CSRF-Token", owner1.csrf())
                                .header("If-Match", "\"" + version + "\"")
                                .cookie(owner1.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("systemRole", "MANAGER"))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> demote2 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(patch("/api/v1/merchant/staff/" + finalOwner2MembershipId)
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-Tenant-Id", kitroomId.toString())
                                .header("X-CSRF-Token", owner2.csrf())
                                .header("If-Match", "\"" + finalOwner2Version + "\"")
                                .cookie(owner2.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of("systemRole", "MANAGER"))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            gate.countDown();
            List<Integer> statuses = List.of(demote1.get(), demote2.get());
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        }

        int remainingOwners = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                kitroomId, () -> rbacRepository.countActiveOwners(kitroomId));
        assertThat(remainingOwners).isEqualTo(1);

        Cookie survivingCookie = mockMvc.perform(get("/api/v1/merchant/staff")
                                        .header("Origin", MERCHANT_ORIGIN)
                                        .header("X-Tenant-Id", kitroomId.toString())
                                        .cookie(owner1.cookie()))
                                .andReturn()
                                .getResponse()
                                .getStatus()
                        == 200
                ? owner1.cookie()
                : owner2.cookie();
        assertTenantLifecycleTransitions(kitroomId, survivingCookie);
    }

    private void assertTenantLifecycleTransitions(UUID kitroomId, Cookie survivingCookie) throws Exception {
        provisioningService.updateTenantStatus(kitroomId, TenantStatus.RESTRICTED, "ops-lifecycle");
        mockMvc.perform(get("/api/v1/merchant/staff")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .cookie(survivingCookie))
                .andExpect(status().isOk());

        provisioningService.updateTenantStatus(kitroomId, TenantStatus.SUSPENDED, "ops-lifecycle");
        mockMvc.perform(get("/api/v1/merchant/staff")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .cookie(survivingCookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_SUSPENDED"));
        mockMvc.perform(get("/api/v1/auth/workspaces")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(survivingCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaces").isEmpty());

        provisioningService.updateTenantStatus(kitroomId, TenantStatus.ARCHIVED, "ops-lifecycle");
        mockMvc.perform(get("/api/v1/merchant/staff")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .cookie(survivingCookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void roleDependentMandatoryMfaStepUpExpiryAndImmediateRevocationEnforcedLive() throws Exception {
        LoginResult ownerLogin = registerAndVerifyMerchant("mfaowner@kitroom.test", "OwnerMfa!2026", "Owner MFA");
        MfaSession owner = enrollMfa(ownerLogin);

        // Staff user initially without MFA.
        LoginResult staffLogin = registerAndVerifyMerchant("nomfa@kitroom.test", "StaffNoMfa!2026", "NoMfa Staff");
        Cookie staffCookie = staffLogin.sessionCookie();
        String staffCsrf = staffLogin.csrfToken();

        UUID ownerId = UUID.fromString(ownerLogin.body().path("userId").asString());
        UUID kitroomId = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand("mfa-gate-key", "kitmfa", "Kit MFA", "Asia/Kolkata", null, "KM"),
                        ownerId)
                .tenantId();

        // Accept CATALOG invitation without MFA -> workspace discovery works!
        inviteAndAccept(
                owner,
                kitroomId,
                new MfaSession(staffCookie, staffCsrf, null),
                "nomfa@kitroom.test",
                SystemRole.CATALOG,
                List.of());
        mockMvc.perform(get("/api/v1/auth/workspaces")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(staffCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaces[0].mfaMandatory").value(false));

        // Find staff membership ID.
        JsonNode members = readStaff(owner.cookie(), kitroomId);
        UUID staffMembershipId = null;
        long staffVersion = 1;
        for (JsonNode m : members) {
            if ("CATALOG".equals(m.path("systemRole").asString())) {
                staffMembershipId = UUID.fromString(m.path("membershipId").asString());
                staffVersion = m.path("version").asLong();
            }
        }
        assertThat(staffMembershipId).isNotNull();

        // Advance clock past owner's 10m step-up window -> promotion rejected with MFA_STEP_UP_REQUIRED.
        testClock.advance(Duration.ofMinutes(11));
        mockMvc.perform(patch("/api/v1/merchant/staff/" + staffMembershipId)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .header("If-Match", "\"" + staffVersion + "\"")
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("systemRole", "MANAGER", "extraPermissions", List.of("REFUND_INITIATE")))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        // Owner refreshes step-up MFA, then promotes staff to MANAGER + REFUND_INITIATE (which mandates MFA!).
        String stepUpCode = totpService.formatCodeForInstant(owner.totpSecret(), testClock.instant());
        MvcResult stepUpRes = mockMvc.perform(post("/api/v1/auth/mfa/step-up")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrf())
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", stepUpCode))))
                .andExpect(status().isOk())
                .andReturn();
        Cookie refreshedOwnerCookie = stepUpRes.getResponse().getCookie("__Host-cos_merchant");
        String refreshedOwnerCsrf = jsonMapper
                .readTree(stepUpRes.getResponse().getContentAsString())
                .path("csrfToken")
                .asString();

        mockMvc.perform(patch("/api/v1/merchant/staff/" + staffMembershipId)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .header("X-CSRF-Token", refreshedOwnerCsrf)
                        .header("If-Match", "\"" + staffVersion + "\"")
                        .cookie(refreshedOwnerCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("systemRole", "MANAGER", "extraPermissions", List.of("REFUND_INITIATE")))))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ETAG, "\"2\""));

        // Staff user's EXISTING session cookie is immediately forced into MFA_ENROLL_REQUIRED!
        mockMvc.perform(get("/api/v1/auth/workspaces")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(staffCookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_ENROLL_REQUIRED"));
        MvcResult degradedSessionRes = mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(staffCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authState").value("MFA_ENROLL_REQUIRED"))
                .andReturn();
        String downgradedCsrf = jsonMapper
                .readTree(degradedSessionRes.getResponse().getContentAsString())
                .path("csrfToken")
                .asString();

        // Staff enrolls TOTP MFA -> now workspaces succeed with mfaMandatory=true and REFUND_INITIATE granted.
        MfaSession enrolledStaff = enrollMfa(new LoginResult(null, staffCookie, downgradedCsrf, List.of()));
        mockMvc.perform(get("/api/v1/auth/workspaces")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(enrolledStaff.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaces[0].mfaMandatory").value(true))
                .andExpect(jsonPath(
                        "$.workspaces[0].effectivePermissions", org.hamcrest.Matchers.hasItem("REFUND_INITIATE")));

        // Verify immediate revocation: owner revokes staff -> existing enrolledStaff cookie is immediately rejected.
        mockMvc.perform(delete("/api/v1/merchant/staff/" + staffMembershipId)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .header("X-CSRF-Token", refreshedOwnerCsrf)
                        .cookie(refreshedOwnerCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"));

        mockMvc.perform(get("/api/v1/merchant/staff")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitroomId.toString())
                        .cookie(enrolledStaff.cookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));

        // Verify staff audit logs exist for role update.
        Integer roleAuditCount = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                kitroomId,
                () -> jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.audit_logs WHERE tenant_id = :t AND action = 'STAFF_ROLE_UPDATED'")
                        .param("t", kitroomId)
                        .query(Integer.class)
                        .single());
        assertThat(roleAuditCount).isEqualTo(1);
    }

    private JsonNode readStaff(Cookie cookie, UUID tenantId) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/merchant/staff")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(cookie))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper.readTree(res.getResponse().getContentAsString()).path("members");
    }

    private void inviteAndAccept(
            MfaSession inviter,
            UUID tenantId,
            MfaSession invitee,
            String inviteeEmail,
            SystemRole role,
            List<String> extraPermissions)
            throws Exception {
        mockMvc.perform(post("/api/v1/merchant/staff/invitations")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", inviter.csrf())
                        .cookie(inviter.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email",
                                inviteeEmail,
                                "systemRole",
                                role.name(),
                                "extraPermissions",
                                extraPermissions))))
                .andExpect(status().isCreated());
        String rawToken = invitationEmails.lastFor(inviteeEmail).rawToken();

        mockMvc.perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", invitee.csrf())
                        .cookie(invitee.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", rawToken))))
                .andExpect(status().isOk());
    }

    private MfaSession enrollMfa(LoginResult login) throws Exception {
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
        return new MfaSession(
                confirmRes.getResponse().getCookie("__Host-cos_merchant"),
                jsonMapper
                        .readTree(confirmRes.getResponse().getContentAsString())
                        .path("csrfToken")
                        .asString(),
                secret);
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

    private record MfaSession(Cookie cookie, String csrf, byte[] totpSecret) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class CapturingInvitationEmailConfig {

        @Bean
        @Primary
        CapturingInvitationEmails capturingInvitationEmails() {
            return new CapturingInvitationEmails();
        }
    }

    static final class CapturingInvitationEmails implements StaffInvitationEmailPort {

        private final CopyOnWriteArrayList<StaffInvitationEmail> messages = new CopyOnWriteArrayList<>();

        @Override
        public boolean dispatchInvitation(StaffInvitationEmail message) {
            messages.add(message);
            return true;
        }

        StaffInvitationEmail lastFor(String email) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i).recipientEmail().equalsIgnoreCase(email)) {
                    return messages.get(i);
                }
            }
            throw new IllegalStateException("No invitation captured for " + email);
        }

        void clear() {
            messages.clear();
        }
    }
}
