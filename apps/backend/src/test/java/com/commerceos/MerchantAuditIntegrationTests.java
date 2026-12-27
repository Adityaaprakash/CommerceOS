package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@Import(WorkspaceRbacAndLastOwnerIntegrationTests.CapturingInvitationEmailConfig.class)
class MerchantAuditIntegrationTests extends AbstractAuthIntegrationTest {

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private AuditRecorder auditRecorder;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void resetDatabase() throws Exception {
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void enforcesFullVsScopedVisibilityAllowlistedMetadataPaginationAndTenantIsolation() throws Exception {
        LoginResult ownerLogin = registerAndVerifyMerchant("aud.owner@kitroom.test", "AudOwner!2026", "Audit Owner");
        EnrolledSession owner = enrollMfa(ownerLogin);
        UUID ownerId = UUID.fromString(ownerLogin.body().path("userId").asString());
        UUID kitTenant = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand("aud-t-1", "audkit", "Audit Kit", "Asia/Kolkata", null, "AK"),
                        ownerId)
                .tenantId();
        UUID otherTenant = provisioningService
                .provisionTenant(
                        new ProvisionTenantCommand("aud-t-2", "audother", "Audit Other", "Asia/Kolkata", null, "AO"))
                .tenantId();

        LoginResult mgrLogin = registerAndVerifyMerchant("aud.mgr@kitroom.test", "AudManager!2026", "Audit Manager");
        UUID mgrId = UUID.fromString(mgrLogin.body().path("userId").asString());
        LoginResult catLogin = registerAndVerifyMerchant("aud.cat@kitroom.test", "AudCatalog!2026", "Audit Catalog");
        UUID catId = UUID.fromString(catLogin.body().path("userId").asString());

        seedAuditFixtures(kitTenant, otherTenant, ownerId, mgrId, catId);

        // OWNER gets FULL scope and allowlisted metadata only (bounded window isolates the 3 seeded events).
        MvcResult fullPage1 = mockMvc.perform(get("/api/v1/merchant/audit-logs")
                        .header("Origin", MERCHANT_ORIGIN)
                        .param("limit", "2")
                        .param("from", "2026-12-27T05:59:00Z")
                        .param("to", "2026-12-27T06:01:00Z")
                        .header("X-Tenant-Id", kitTenant.toString())
                        .cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("FULL"))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        String fullBody1 = fullPage1.getResponse().getContentAsString();
        assertThat(fullBody1).doesNotContain("OTHER-999");
        assertThat(fullBody1).doesNotContain("unexpectedSecretField");
        assertThat(fullBody1).doesNotContain("drop-me");
        assertThat(fullBody1).doesNotContain("internalUrl");
        JsonNode json1 = jsonMapper.readTree(fullBody1);
        String cursor = json1.path("nextCursor").asString();
        assertThat(cursor).isNotBlank();

        // Cursor bound to tenant + filters rejects cross-filter reuse.
        mockMvc.perform(get("/api/v1/merchant/audit-logs")
                        .header("Origin", MERCHANT_ORIGIN)
                        .param("limit", "2")
                        .param("from", "2026-12-27T05:59:00Z")
                        .param("to", "2026-12-27T06:01:00Z")
                        .param("action", "ORDER_SHIPPED")
                        .param("cursor", cursor)
                        .header("X-Tenant-Id", kitTenant.toString())
                        .cookie(owner.cookie()))
                .andExpect(status().isBadRequest());

        // Second page returns STAFF_ROLE_UPDATED cleanly.
        mockMvc.perform(get("/api/v1/merchant/audit-logs")
                        .header("Origin", MERCHANT_ORIGIN)
                        .param("limit", "2")
                        .param("from", "2026-12-27T05:59:00Z")
                        .param("to", "2026-12-27T06:01:00Z")
                        .param("cursor", cursor)
                        .header("X-Tenant-Id", kitTenant.toString())
                        .cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.items[?(@.action=='STAFF_ROLE_UPDATED')]").isNotEmpty());

        // MANAGER gets SCOPED view: sees ORDER_SHIPPED, excludes STAFF_* and PLATFORM_USER.
        MvcResult scopedRes = mockMvc.perform(get("/api/v1/merchant/audit-logs")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitTenant.toString())
                        .cookie(mgrLogin.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("SCOPED"))
                .andExpect(jsonPath("$.items[?(@.action=='ORDER_SHIPPED')]").isNotEmpty())
                .andReturn();
        String scopedBody = scopedRes.getResponse().getContentAsString();
        assertThat(scopedBody).doesNotContain("STAFF_ROLE_UPDATED");
        assertThat(scopedBody).doesNotContain("STAFF_INITIAL_OWNER_ASSIGNED");
        assertThat(scopedBody).doesNotContain("PLATFORM_USER");
        assertThat(scopedBody).doesNotContain("OTHER-999");

        // CATALOG lacks audit permission -> 403.
        mockMvc.perform(get("/api/v1/merchant/audit-logs")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitTenant.toString())
                        .cookie(catLogin.sessionCookie()))
                .andExpect(status().isForbidden());

        // Forged X-Tenant-Id -> 403.
        mockMvc.perform(get("/api/v1/merchant/audit-logs")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", otherTenant.toString())
                        .cookie(owner.cookie()))
                .andExpect(status().isForbidden());

        // Invalid date window -> 422.
        mockMvc.perform(get("/api/v1/merchant/audit-logs")
                        .header("Origin", MERCHANT_ORIGIN)
                        .param("from", "2026-12-28T00:00:00Z")
                        .param("to", "2026-12-27T00:00:00Z")
                        .header("X-Tenant-Id", kitTenant.toString())
                        .cookie(owner.cookie()))
                .andExpect(status().isUnprocessableContent());

        // Read-only: POST rejected.
        mockMvc.perform(post("/api/v1/merchant/audit-logs")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitTenant.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .cookie(owner.cookie()))
                .andExpect(status().isMethodNotAllowed());
    }

    private void seedAuditFixtures(UUID kitTenant, UUID otherTenant, UUID ownerId, UUID mgrId, UUID catId) {
        tenantTxExecutor.executeInNewTenantTransactionWithoutResult(kitTenant, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.memberships(
                                id, tenant_id, merchant_user_id, system_role,
                                extra_permissions, status, version, created_at, updated_at)
                            VALUES (gen_random_uuid(), :t, :mgr, 'MANAGER', '{}'::text[], 'ACTIVE', 1, now(), now()),
                                   (gen_random_uuid(), :t, :cat, 'CATALOG', '{}'::text[], 'ACTIVE', 1, now(), now())
                            """)
                    .param("t", kitTenant)
                    .param("mgr", mgrId)
                    .param("cat", catId)
                    .update();

            Instant base = Instant.parse("2026-12-27T06:00:00Z");
            auditRecorder.recordTenant(new TenantAuditEntry(
                    kitTenant,
                    ownerId.toString(),
                    ActorType.MERCHANT_USER,
                    null,
                    "STAFF_ROLE_UPDATED",
                    "membership:m1",
                    AuditResult.SUCCESS,
                    Map.of("role", "MANAGER", "extraPermissions", "FINANCE_EXPORT", "unexpectedSecretField", "drop-me"),
                    base.plusSeconds(10),
                    "corr-staff-1"));
            auditRecorder.recordTenant(new TenantAuditEntry(
                    kitTenant,
                    ownerId.toString(),
                    ActorType.MERCHANT_USER,
                    null,
                    "ORDER_SHIPPED",
                    "order:ord-100",
                    AuditResult.SUCCESS,
                    Map.of("orderNumber", "ORD-100", "status", "SHIPPED", "internalUrl", "https://internal.local"),
                    base.plusSeconds(20),
                    "corr-ord-1"));
            auditRecorder.recordTenant(new TenantAuditEntry(
                    kitTenant,
                    "system:platform",
                    ActorType.PLATFORM_USER,
                    null,
                    "ORDER_NOTE_VIEWED",
                    "order:ord-100",
                    AuditResult.SUCCESS,
                    Map.of("orderNumber", "ORD-100"),
                    base.plusSeconds(30),
                    "corr-plat-1"));
        });

        tenantTxExecutor.executeInNewTenantTransactionWithoutResult(
                otherTenant,
                () -> auditRecorder.recordTenant(new TenantAuditEntry(
                        otherTenant,
                        "other-actor",
                        ActorType.MERCHANT_USER,
                        null,
                        "ORDER_SHIPPED",
                        "order:other-999",
                        AuditResult.SUCCESS,
                        Map.of("orderNumber", "OTHER-999"),
                        Instant.parse("2026-12-27T06:05:00Z"),
                        "corr-other-1")));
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
        String clean = base32.replace("=", "").toUpperCase(Locale.ROOT);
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
