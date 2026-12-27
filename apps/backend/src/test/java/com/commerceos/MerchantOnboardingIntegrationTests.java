package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.payments.application.TestPaymentInitiationPort;
import com.commerceos.payments.application.TestPaymentInitiationPort.ConnectionReadinessSummary;
import com.commerceos.payments.application.TestPaymentInitiationPort.TestPaymentOutcome;
import com.commerceos.payments.domain.PaymentConnectionStatus;
import com.commerceos.payments.domain.PaymentConnectionValidationStatus;
import com.commerceos.platformops.internal.notification.CommerceOrderNotificationContextService;
import com.commerceos.platformops.internal.notification.NotificationEventMappingPolicy;
import com.commerceos.platformops.internal.notification.NotificationTemplateKey;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Import(WorkspaceRbacAndLastOwnerIntegrationTests.CapturingInvitationEmailConfig.class)
class MerchantOnboardingIntegrationTests extends AbstractAuthIntegrationTest {

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private CommerceOrderNotificationContextService notificationContextService;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private TestPaymentInitiationPort testPaymentPort;

    @BeforeEach
    void resetDatabase() throws Exception {
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void computesReadinessRunsIsolatedTestCheckoutReleasesStockAndSuppressesNotifications() throws Exception {
        LoginResult ownerLogin = registerAndVerifyMerchant("onb.owner@kitroom.test", "OnbOwner!2026", "Onb Owner");
        EnrolledSession owner = enrollMfa(ownerLogin);
        UUID ownerId = UUID.fromString(ownerLogin.body().path("userId").asString());
        UUID tenantId = provisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand("onb-t-1", "onbkit", "Onb Kit", "Asia/Kolkata", null, "OK"), ownerId)
                .tenantId();
        UUID otherTenant = provisioningService
                .provisionTenant(new ProvisionTenantCommand("onb-t-2", "onbother", "Other", "Asia/Kolkata", null, "OT"))
                .tenantId();

        UUID variantId = seedCatalogInventoryAndShipping(tenantId);
        UUID connId = UUID.randomUUID();
        when(testPaymentPort.findTestConnectionSummary(tenantId))
                .thenReturn(Optional.of(new ConnectionReadinessSummary(
                        connId,
                        "pconn_test_1",
                        "rzp_test_****0001",
                        PaymentConnectionStatus.ACTIVE,
                        PaymentConnectionValidationStatus.VERIFIED,
                        testClock.instant().minusSeconds(60),
                        testClock.instant().minusSeconds(60))));
        when(testPaymentPort.hasVerifiedLiveConnection(tenantId)).thenReturn(false);

        // Incomplete initially: testCheckout is NOT_STARTED.
        mockMvc.perform(get("/api/v1/merchant/onboarding/readiness")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canRunTestCheckout").value(true))
                .andExpect(jsonPath("$.allEngineeringChecksReady").value(false))
                .andExpect(jsonPath("$.publicationGateStatus").value("PHASE_10A_PLATFORM_CONTROLLED"));

        // Unserviceable PIN rejected cleanly (422).
        mockMvc.perform(post("/api/v1/merchant/onboarding/test-checkout")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .header("Idempotency-Key", "onb-bad-pin-key")
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("variantId", variantId.toString(), "quantity", 1, "postalCode", "899999"))))
                .andExpect(status().isUnprocessableContent());

        // Successful TEST checkout creates is_test order, releases hold, and verifies onboarding.
        when(testPaymentPort.initiateTestOrderPayment(eq(tenantId), any(), any(Long.class), eq("INR"), any()))
                .thenReturn(new TestPaymentOutcome(
                        true, UUID.randomUUID(), "order_test_9g5_1", connId, "pconn_test_1", null, null));

        MvcResult runRes = mockMvc.perform(post("/api/v1/merchant/onboarding/test-checkout")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .header("Idempotency-Key", "onb-ok-key-0001")
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("variantId", variantId.toString(), "quantity", 2, "postalCode", "560001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"))
                .andExpect(jsonPath("$.reservationReleased").value(true))
                .andExpect(jsonPath("$.paymentMode").value("TEST"))
                .andReturn();
        JsonNode runJson = jsonMapper.readTree(runRes.getResponse().getContentAsString());
        UUID testOrderId = UUID.fromString(runJson.path("orderId").asString());

        // Duplicate submission replays idempotently.
        mockMvc.perform(post("/api/v1/merchant/onboarding/test-checkout")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrf())
                        .header("Idempotency-Key", "onb-ok-key-0001")
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("variantId", variantId.toString(), "quantity", 2, "postalCode", "560001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true))
                .andExpect(jsonPath("$.orderId").value(testOrderId.toString()));

        // Verify inventory untouched, order is_test=true, and notifications suppressed!
        tenantTxExecutor.executeInNewTenantTransactionWithoutResult(tenantId, () -> {
            var inv = jdbcClient
                    .sql("SELECT on_hand, reserved, allocated FROM public.inventory_items WHERE tenant_id = :t")
                    .param("t", tenantId)
                    .query((rs, rn) -> rs.getInt(1) + ":" + rs.getInt(2) + ":" + rs.getInt(3))
                    .single();
            assertThat(inv).isEqualTo("10:0:0");
            Boolean isTest = jdbcClient
                    .sql("SELECT is_test FROM public.orders WHERE id = :o")
                    .param("o", testOrderId)
                    .query(Boolean.class)
                    .single();
            assertThat(isTest).isTrue();
            var decision = new NotificationEventMappingPolicy.NotificationMappingDecision(
                    NotificationEventMappingPolicy.Action.SEND_EMAIL,
                    NotificationTemplateKey.ORDER_CONFIRMED,
                    1,
                    "ORDER",
                    testOrderId.toString(),
                    testOrderId.toString(),
                    objectMapper.createObjectNode());
            var ctx = notificationContextService.loadForCommerceEvent(tenantId, decision, "noreply@commerceos.test");
            assertThat(ctx.eligibleForDelivery()).isFalse();
            assertThat(ctx.testOrder()).isTrue();
        });

        // Forged X-Tenant-Id rejected.
        mockMvc.perform(get("/api/v1/merchant/onboarding/readiness")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", otherTenant.toString())
                        .cookie(owner.cookie()))
                .andExpect(status().isForbidden());
    }

    private UUID seedCatalogInventoryAndShipping(UUID tenantId) {
        UUID productId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        UUID locId = UUID.randomUUID();
        Instant now = testClock.instant();
        tenantTxExecutor.executeInNewTenantTransactionWithoutResult(tenantId, () -> {
            jdbcClient.sql("""
                            UPDATE public.tenant_settings
                            SET legal_name = 'Kitroom Test Pvt Ltd',
                                support_email = 'help@kitroom.test',
                                grievance_officer_name = 'Priya Rao',
                                grievance_officer_contact = 'grievance@kitroom.test'
                            WHERE tenant_id = :t
                            """).param("t", tenantId).update();
            jdbcClient.sql("""
                            INSERT INTO public.stock_locations(
                                id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                                country_code, active, version, created_at, updated_at)
                            VALUES (:loc, :t, 'main-wh', 'Main', '1 MG Rd', 'Bengaluru', 'KA', '560001',
                                    'IN', true, 1, now(), now())
                            """).param("loc", locId).param("t", tenantId).update();
            jdbcClient.sql("""
                            INSERT INTO public.products(
                                id, tenant_id, title, slug, status, published_at, version, created_at, updated_at)
                            VALUES (:p, :t, 'Test Tee', 'test-tee', 'PUBLISHED', now(), 1, now(), now())
                            """).param("p", productId).param("t", tenantId).update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants(
                                id, tenant_id, product_id, sku, option_signature, price_paise,
                                currency, active, weight_g, version, created_at, updated_at)
                            VALUES (:v, :t, :p, 'TEST-TEE-M', 'M', 99900, 'INR', true, 300, 1, now(), now())
                            """)
                    .param("v", variantId)
                    .param("t", tenantId)
                    .param("p", productId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.inventory_items(
                                id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                                quarantine, version, created_at, updated_at)
                            VALUES (gen_random_uuid(), :t, :v, :loc, 10, 0, 0, 0, 1, now(), now())
                            """)
                    .param("t", tenantId)
                    .param("v", variantId)
                    .param("loc", locId)
                    .update();
            jdbcClient.sql("""
                            INSERT INTO public.shipping_zones(
                                id, tenant_id, name, postal_rules, method, rate_rules, cod_rules,
                                active, version, created_at, updated_at)
                            VALUES (gen_random_uuid(), :t, 'BLR', '{"pins":["560001"]}'::jsonb,
                                    'FLAT', '{"flatChargePaise":9900}'::jsonb, '{"enabled":false}'::jsonb,
                                    true, 1, now(), now())
                            """).param("t", tenantId).update();
        });
        assertThat(now).isNotNull();
        return variantId;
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
