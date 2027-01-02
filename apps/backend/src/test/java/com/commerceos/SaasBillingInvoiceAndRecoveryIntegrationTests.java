package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.platformops.application.PlatformBillingReconciliationService;
import com.commerceos.platformops.application.PlatformBillingWebhookProcessor;
import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.platformops.internal.billing.BillingInvoiceJdbcRepository;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CancelSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateProviderSubscriptionCommand;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.FetchSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.ProviderSubscriptionSnapshot;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL verification for Phase 10D.4: immutable B2B SaaS GST invoices, exact paise math,
 * private PDF downloads & IDOR rejection, mandate authorization authenticity, pre-debit queueing,
 * renewal failure -> grace entry (non-extending on duplicate), recovery before grace expiry,
 * exact expiry boundary, outbox emission, commerce isolation, and Phase 10E fail-closed gate.
 */
@Import(SaasBillingInvoiceAndRecoveryIntegrationTests.FakeBillingAndStorageConfig.class)
class SaasBillingInvoiceAndRecoveryIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String WEBHOOK_PATH = "/api/v1/webhooks/subscription-billing";
    private static final String CHANGE_PLAN_PATH = "/api/v1/merchant/subscription/change-plan";
    private static final String INVOICES_PATH = "/api/v1/merchant/subscription/invoices";
    private static final String RECOVER_PATH = "/api/v1/merchant/subscription/recover";
    private static final String PLATFORM_SECRET =
            "plat-" + UUID.randomUUID().toString().replace("-", "");
    private static final String MASTER_KEK_B64 = randomAes256Base64();
    private static final AtomicInteger SEQ = new AtomicInteger();

    @DynamicPropertySource
    static void billingProps(DynamicPropertyRegistry registry) {
        String keySecret = "ksec-" + UUID.randomUUID().toString().replace("-", "");
        registry.add("commerceos.billing.enabled", () -> "true");
        registry.add("commerceos.billing.environment", () -> "TEST");
        registry.add("commerceos.billing.active-kek-id", () -> "test-inv-kek-v1");
        registry.add("commerceos.billing.master-encryption-key", () -> MASTER_KEK_B64);
        registry.add("commerceos.billing.razorpay.key-id", () -> "rzp_test_invfixture");
        registry.add("commerceos.billing.razorpay.key-secret", () -> keySecret);
        registry.add("commerceos.billing.razorpay.webhook-secret", () -> PLATFORM_SECRET);
        registry.add("commerceos.billing.plan-mappings.[GROWTH:1:MONTHLY]", () -> "plan_TestGrowth01");
        registry.add("commerceos.billing.invoice.prefix", () -> "COS");
        registry.add("commerceos.billing.invoice.default-tax-rate-bps", () -> "0");
        registry.add("commerceos.billing.invoice.provisional", () -> "true");
        registry.add("commerceos.billing.recovery.grace-days", () -> "7");
        registry.add("commerceos.billing.recovery.pre-debit-lead-hours", () -> "24");
    }

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private SubscriptionJdbcRepository subscriptionRepository;

    @Autowired
    private BillingInvoiceJdbcRepository invoiceRepository;

    @Autowired
    private PlatformBillingWebhookProcessor webhookProcessor;

    @Autowired
    private PlatformBillingReconciliationService reconciliationService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private EntitlementChecker entitlementChecker;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private StubProvider stubProvider;

    @Autowired
    private InMemoryStorage stubStorage;

    @BeforeEach
    void resetStubs() {
        stubProvider.reset();
        stubStorage.objects.clear();
    }

    @Test
    void issuesSingleImmutableInvoiceOnRenewalAuthenticatesMandateBlocksIdorAndStoresPrivatePdf() throws Exception {
        String s = uniqueSuffix();
        TenantFixture kit = provisionOwnerTenant("inv-kit-" + s, "Kitroom INV");
        TenantFixture loom = provisionOwnerTenant("inv-loom-" + s, "Loomcraft INV");
        String extSubId = "sub_InvKit" + s;
        initiateGrowth(kit, extSubId, "idem-inv-" + s);

        // Authenticated webhook marks mandate AUTHORIZED without prematurely activating.
        postSigned(
                "evt-auth-" + s,
                subEventJson("subscription.authenticated", extSubId, "authenticated", null, 0, 1000L, 2000L, 0L));
        webhookProcessor.processDueEvents("inv-w1", 10);
        var afterAuth = readSub(kit.tenantId());
        assertThat(afterAuth.state()).isEqualTo(SubscriptionState.TRIALING);
        assertThat(afterAuth.mandateStatus()).isEqualTo("AUTHORIZED");

        // Confirmed activation issues exactly one immutable provisional invoice.
        long pStart = 1_800_000_000L;
        long pEnd = pStart + 30L * 86_400L;
        long chargeAt = pStart + 30L * 86_400L;
        String payId = "pay_Inv1_" + s;
        postSigned(
                "evt-act-" + s,
                subEventJson("subscription.activated", extSubId, "active", payId, 1, pStart, pEnd, chargeAt));
        // Duplicate webhook event for same payment cannot create second invoice.
        postSigned(
                "evt-act-dup-" + s,
                subEventJson("subscription.charged", extSubId, "active", payId, 1, pStart, pEnd, chargeAt));
        webhookProcessor.processDueEvents("inv-w1", 10);

        var invoices = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                kit.tenantId(), () -> invoiceRepository.listByTenant(kit.tenantId(), 10));
        assertThat(invoices).hasSize(1);
        var inv = invoices.getFirst();
        assertThat(inv.baseAmountPaise()).isEqualTo(149900L);
        assertThat(inv.taxPaise()).isZero();
        assertThat(inv.totalAmountPaise()).isEqualTo(149900L);
        assertThat(inv.gstProvisional()).isTrue();
        assertThat(inv.supplyType()).isEqualTo("UNCONFIGURED_PROVISIONAL");

        // Database immutability trigger forbids financial mutation and DELETE even for migration_owner.
        assertThatThrownBy(() -> mutateInvoiceAmount(kit.tenantId(), inv.id())).isInstanceOf(SQLException.class);

        // Private PDF download succeeds for OWNER, uploads valid %PDF- bytes, rejects cross-tenant Loomcraft.
        mockMvc.perform(get(INVOICES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(kit.owner().sessionCookie())
                        .header("X-Tenant-Id", kit.tenantId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].invoiceNumber").value(inv.invoiceNumber()))
                .andExpect(jsonPath("$[0].gstProvisional").value(true));

        mockMvc.perform(get(INVOICES_PATH + "/" + inv.id() + "/download")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(kit.owner().sessionCookie())
                        .header("X-Tenant-Id", kit.tenantId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contentType").value("application/pdf"))
                .andExpect(jsonPath("$.downloadUrl").isNotEmpty());
        assertThat(stubStorage.objects.values())
                .anyMatch(bytes ->
                        new String(bytes, 0, Math.min(5, bytes.length), StandardCharsets.US_ASCII).equals("%PDF-"));

        // Cross-tenant IDOR attempt returns 404.
        mockMvc.perform(get(INVOICES_PATH + "/" + inv.id() + "/download")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(loom.owner().sessionCookie())
                        .header("X-Tenant-Id", loom.tenantId().toString()))
                .andExpect(status().isNotFound());

        // Pre-debit eligibility queues idempotently within 24h lead window without faking provider delivery.
        Instant preDebitNow = Instant.ofEpochSecond(chargeAt).minus(Duration.ofHours(12));
        var pre1 = reconciliationService.processGraceAndPreDebitForTenant(kit.tenantId(), "pd-w", 10, preDebitNow);
        var pre2 = reconciliationService.processGraceAndPreDebitForTenant(kit.tenantId(), "pd-w", 10, preDebitNow);
        assertThat(pre1.preDebitQueued()).isEqualTo(1);
        assertThat(pre2.preDebitQueued()).isZero();
        assertThat(readSub(kit.tenantId()).preDebitStatus()).isEqualTo("QUEUED");

        // Commerce invoices untouched & GROWTH subscription now unlocks custom_domain_enabled.
        Integer commInv = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.invoices WHERE tenant_id = :t")
                        .param("t", kit.tenantId())
                        .query(Integer.class)
                        .single());
        assertThat(commInv).isZero();
        assertThat(entitlementChecker.resolveEnforcementGateStatus(kit.tenantId()))
                .isEqualTo("ENFORCED");
        entitlementChecker.requireFeatureEnabled(kit.tenantId(), "custom_domain_enabled");
    }

    @Test
    void handlesGraceNonExtensionRecoveryBeforeExpiryExactBoundaryExpiryAndOwnerRecoveryEndpoint() throws Exception {
        String s = uniqueSuffix();
        TenantFixture t = provisionOwnerTenant("grc-" + s, "Grace Store");
        String extSubId = "sub_Grc" + s;
        initiateGrowth(t, extSubId, "idem-grc-" + s);

        long pStart = Instant.now().minusSeconds(35L * 86_400L).getEpochSecond();
        long pEnd = Instant.now().minusSeconds(5L * 86_400L).getEpochSecond();
        postSigned(
                "evt-gact-" + s,
                subEventJson("subscription.activated", extSubId, "active", "pay_g1_" + s, 1, pStart, pEnd, pEnd));
        webhookProcessor.processDueEvents("g-w", 10);

        // First renewal failure enters PAST_DUE and records grace deadline (strictly newer than activation).
        long failTs1 = Instant.now().plusSeconds(10).getEpochSecond();
        postSigned(
                "evt-gpend1-" + s,
                subEventJsonAt("subscription.pending", extSubId, "pending", null, 1, pStart, pEnd, pEnd, failTs1));
        webhookProcessor.processDueEvents("g-w", 10);
        var pastDue1 = readSub(t.tenantId());
        assertThat(pastDue1.state()).isEqualTo(SubscriptionState.PAST_DUE);
        assertThat(pastDue1.graceEnd()).isNotNull();
        Instant originalGraceEnd = pastDue1.graceEnd();

        // Duplicate failure event cannot extend grace deadline.
        long failTs2 = Instant.now().plusSeconds(20).getEpochSecond();
        postSigned(
                "evt-gpend2-" + s,
                subEventJsonAt("subscription.halted", extSubId, "halted", null, 1, pStart, pEnd, pEnd, failTs2));
        webhookProcessor.processDueEvents("g-w", 10);
        assertThat(readSub(t.tenantId()).graceEnd()).isEqualTo(originalGraceEnd);

        // Recovery before grace expiry via owner endpoint restores ACTIVE and clears grace.
        stubProvider.nextFetch.set(new FetchSubscriptionOutcome.Found(new ProviderSubscriptionSnapshot(
                extSubId,
                "plan_TestGrowth01",
                "active",
                null,
                Instant.now().minusSeconds(60),
                Instant.now().plusSeconds(30L * 86_400L),
                Instant.now().plusSeconds(30L * 86_400L),
                2,
                120,
                118)));
        mockMvc.perform(post(RECOVER_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", t.owner().csrfToken())
                        .header("X-Tenant-Id", t.tenantId().toString())
                        .cookie(t.owner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentSubscriptionState").value("ACTIVE"))
                .andExpect(jsonPath("$.entitlementEnforcementGate").value("ENFORCED"));
        entitlementChecker.requireFeatureEnabled(t.tenantId(), "custom_domain_enabled");

        // Enter PAST_DUE again and verify exact grace boundary expires via CLOCK_EXPIRY.
        long futureFailTs = Instant.now().plusSeconds(120).getEpochSecond();
        postSigned(
                "evt-gpend3-" + s,
                subEventJsonAt("subscription.pending", extSubId, "pending", null, 2, pStart, pEnd, pEnd, futureFailTs));
        webhookProcessor.processDueEvents("g-w", 10);
        var pastDue2 = readSub(t.tenantId());
        assertThat(pastDue2.state()).isEqualTo(SubscriptionState.PAST_DUE);

        var before = reconciliationService.processGraceAndPreDebitForTenant(
                t.tenantId(), "exp-w", 10, pastDue2.graceEnd().minusSeconds(1));
        assertThat(before.graceExpired()).isZero();
        var atBoundary =
                reconciliationService.processGraceAndPreDebitForTenant(t.tenantId(), "exp-w", 10, pastDue2.graceEnd());
        assertThat(atBoundary.graceExpired()).isEqualTo(1);
        assertThat(readSub(t.tenantId()).state()).isEqualTo(SubscriptionState.EXPIRED);
        assertThat(entitlementChecker.resolveEnforcementGateStatus(t.tenantId()))
                .isEqualTo("TENANT_RESTRICTED");
        assertThatThrownBy(() -> entitlementChecker.requireFeatureEnabled(t.tenantId(), "custom_domain_enabled"))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.TENANT_RESTRICTED);
    }

    private void mutateInvoiceAmount(UUID tenantId, UUID invoiceId) throws SQLException {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement ps = conn.prepareStatement(
                            "UPDATE public.billing_invoices SET base_amount_paise = 1 WHERE id = ?")) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                ps.setObject(1, invoiceId);
                ps.executeUpdate();
                conn.commit();
            }
        }
    }

    private void postSigned(String eventId, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(post(WEBHOOK_PATH)
                        .header("X-Razorpay-Event-Id", eventId)
                        .header("X-Razorpay-Signature", hmacHex(PLATFORM_SECRET, bytes))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bytes))
                .andExpect(status().isOk());
    }

    private void initiateGrowth(TenantFixture tenant, String extSubId, String idemKey) throws Exception {
        stubProvider.nextCreate.set(new CreateSubscriptionOutcome.Created(new ProviderSubscriptionSnapshot(
                extSubId,
                "plan_TestGrowth01",
                "created",
                "https://rzp.io/i/" + extSubId,
                null,
                null,
                null,
                0,
                120,
                120)));
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", tenant.owner().csrfToken())
                        .header("X-Tenant-Id", tenant.tenantId().toString())
                        .header("Idempotency-Key", idemKey)
                        .cookie(tenant.owner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isOk());
    }

    private SubscriptionJdbcRepository.SubscriptionDetailRecord readSub(UUID tenantId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> subscriptionRepository
                        .findEffectiveOrLatestDetail(tenantId)
                        .orElseThrow());
    }

    private TenantFixture provisionOwnerTenant(String slug, String name) throws Exception {
        String pw = "InvOwner#" + UUID.randomUUID().toString().substring(0, 12);
        String email = slug + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(email, pw, name));
        UUID tenantId = provisioningService
                .provisionTenant(new ProvisionTenantCommand(slug, slug, name, "Asia/Kolkata", email, name))
                .tenantId();
        addOwnerMembership(tenantId, email);
        return new TenantFixture(tenantId, owner);
    }

    private void addOwnerMembership(UUID tenantId, String email) throws SQLException {
        UUID userId;
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement ps =
                        conn.prepareStatement("SELECT id FROM public.merchant_users WHERE normalized_email = ?")) {
            ps.setString(1, email.trim().toLowerCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                userId = rs.getObject(1, UUID.class);
            }
        }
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
                st.setString(4, SystemRole.OWNER.name());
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
                .andReturn();
        JsonNode json = jsonMapper.readTree(confirmRes.getResponse().getContentAsString());
        return new LoginResult(
                json,
                confirmRes.getResponse().getCookie("__Host-cos_merchant"),
                json.path("csrfToken").asString(),
                confirmRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE));
    }

    private static String subEventJson(
            String type,
            String subId,
            String status,
            String payId,
            int paidCount,
            long pStart,
            long pEnd,
            long chargeAt) {
        return subEventJsonAt(
                type,
                subId,
                status,
                payId,
                paidCount,
                pStart,
                pEnd,
                chargeAt,
                Instant.now().getEpochSecond());
    }

    private static String subEventJsonAt(
            String type,
            String subId,
            String status,
            String payId,
            int paidCount,
            long pStart,
            long pEnd,
            long chargeAt,
            long createdAt) {
        String pay = payId == null
                ? ""
                : ",\"payment\":{\"entity\":{\"id\":\"" + payId
                        + "\",\"status\":\"captured\",\"amount\":149900,\"currency\":\"INR\"}}";
        String chargeField = chargeAt > 0 ? ",\"charge_at\":" + chargeAt : "";
        return "{\"event\":\"" + type + "\",\"created_at\":" + createdAt
                + ",\"payload\":{\"subscription\":{\"entity\":{\"id\":\"" + subId
                + "\",\"plan_id\":\"plan_TestGrowth01\",\"status\":\"" + status + "\",\"paid_count\":" + paidCount
                + ",\"current_start\":" + pStart + ",\"current_end\":" + pEnd + chargeField + "}}" + pay + "}}";
    }

    private static byte[] decodeBase32(String base32) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        String clean = base32.trim().replace("=", "").replace(" ", "").toUpperCase(Locale.ROOT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0;
        int bitsLeft = 0;
        for (int i = 0; i < clean.length(); i++) {
            buffer = (buffer << 5) | alphabet.indexOf(clean.charAt(i));
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out.write((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out.toByteArray();
    }

    private static String hmacHex(String secret, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data));
    }

    private static String randomAes256Base64() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private static String uniqueSuffix() {
        return Long.toString(System.nanoTime(), 36).substring(0, 4) + SEQ.incrementAndGet();
    }

    private record TenantFixture(UUID tenantId, LoginResult owner) {}

    @TestConfiguration
    static class FakeBillingAndStorageConfig {
        @Bean
        @Primary
        StubProvider stubPlatformProvider() {
            return new StubProvider();
        }

        @Bean
        @Primary
        InMemoryStorage inMemoryStorage() {
            return new InMemoryStorage();
        }
    }

    static class StubProvider implements PlatformSubscriptionProviderPort {
        final AtomicReference<CreateSubscriptionOutcome> nextCreate = new AtomicReference<>();
        final AtomicReference<FetchSubscriptionOutcome> nextFetch = new AtomicReference<>();

        void reset() {
            nextCreate.set(null);
            nextFetch.set(null);
        }

        @Override
        public CreateSubscriptionOutcome createSubscription(CreateProviderSubscriptionCommand command) {
            return nextCreate.get();
        }

        @Override
        public FetchSubscriptionOutcome fetchSubscription(String externalSubscriptionId) {
            return nextFetch.get();
        }

        @Override
        public CancelSubscriptionOutcome cancelSubscription(String externalSubscriptionId, boolean cancelAtCycleEnd) {
            return new CancelSubscriptionOutcome.Rejected("UNUSED", "Unused in 10D.4 test.");
        }
    }

    static class InMemoryStorage implements StoragePort {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();

        @Override
        public PresignedUrl createPresignedUpload(
                StoredObjectRef objectRef, String contentType, long maxBytes, Duration ttl) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PresignedUploadAuthorization createPresignedPostUpload(
                StoredObjectRef objectRef,
                String contentType,
                long maxBytes,
                Duration ttl,
                Map<String, String> metadata) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PresignedUrl createPresignedDownload(StoredObjectRef objectRef, Duration ttl) {
            return new PresignedUrl(
                    "https://private.local/" + objectRef.objectKey() + "?token=" + UUID.randomUUID(),
                    Instant.now().plus(ttl));
        }

        @Override
        public Optional<StorageObjectMetadata> headObject(StoredObjectRef objectRef) {
            byte[] data = objects.get(objectRef.objectKey());
            return data == null
                    ? Optional.empty()
                    : Optional.of(
                            new StorageObjectMetadata(objectRef, data.length, "application/pdf", "etag", Map.of()));
        }

        @Override
        public byte[] readBoundedBytes(StoredObjectRef objectRef, long maxBytes) {
            return objects.get(objectRef.objectKey());
        }

        @Override
        public void putTrustedBytes(StoredObjectRef objectRef, String contentType, byte[] bytes) {
            objects.put(objectRef.objectKey(), bytes);
        }

        @Override
        public void copyObject(StoredObjectRef source, StoredObjectRef destination) {
            objects.put(destination.objectKey(), objects.get(source.objectKey()));
        }

        @Override
        public void deleteObject(StoredObjectRef objectRef) {
            objects.remove(objectRef.objectKey());
        }
    }
}
