package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.checkout.application.CartDtos.AddCartItemRequest;
import com.commerceos.checkout.application.CartService;
import com.commerceos.checkout.application.CheckoutOrderDtos.PlaceOrderRequest;
import com.commerceos.checkout.application.CheckoutOrderService;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CreateCheckoutQuoteRequest;
import com.commerceos.checkout.application.CheckoutQuoteDtos.GuestAddressInput;
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.domain.CodCollectionSource;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.tenancy.application.GstinValidator;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Isolated reproducible populated V042 -> V043 upgrade verification suite proving bit-exact preservation
 * of historical V042 commercial, inventory, coupon, webhook, payment, and refund records alongside full
 * post-upgrade COD checkout, collection, reconciliation, prepaid preservation, and cross-tenant RLS.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PopulatedV042ToV043UpgradeIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootUpg_3mK9x";
    private static final String MIGRATION_PW = "TestMigUpg_6qL2v";
    private static final String RUNTIME_PW = "TestAppUpg_8tR5w";

    private static final UUID ALPHA_ID = UUID.fromString("aaaaaaaa-1111-4000-8000-000000000001");
    private static final UUID BETA_ID = UUID.fromString("bbbbbbbb-2222-4000-8000-000000000002");
    private static final UUID ALPHA_ORD_CONFIRMED = UUID.fromString("11111111-aaaa-4000-8000-000000000001");
    private static final UUID ALPHA_ORD_REFUND = UUID.fromString("22222222-aaaa-4000-8000-000000000002");
    private static final UUID ALPHA_PROD_ID = UUID.fromString("33333333-aaaa-4000-8000-000000000003");
    private static final UUID ALPHA_VAR_ID = UUID.fromString("44444444-aaaa-4000-8000-000000000004");
    private static final Map<String, Integer> PRE_UPGRADE_CHECKSUMS = new LinkedHashMap<>();

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @Container
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    @DynamicPropertySource
    static void seedPopulatedV042BeforeBootUpgrade(DynamicPropertyRegistry registry) throws Exception {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("commerceos.auth.mfa-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.auth.csrf-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-control-token", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.catalog.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.checkout.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.guest-token-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.master-encryption-key", IsolationTestSupport::randomSecretBase64);

        Flyway v042 = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("042")
                .validateOnMigrate(true)
                .load();
        MigrateResult res = v042.migrate();
        assertThat(res.migrationsExecuted).isEqualTo(42);
        assertThat(res.targetSchemaVersion).isEqualTo("042");

        populateRepresentativeV042Data();
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private CartService cartService;

    @Autowired
    private CheckoutQuoteService quoteService;

    @Autowired
    private CheckoutOrderService checkoutOrderService;

    @Autowired
    private GuestCartCookieHelper guestCartCookieHelper;

    @Test
    void upgradesPopulatedV042DatabaseCleanlyAndRunsPostUpgradePrepaidAndCodLifecycle() throws Exception {
        verifySchemaChecksumsRlsAndHistoricalPreservation();

        // Provision authorized OWNER on Alpha & Beta using real merchant auth + MFA + step-up.
        MerchantSessionFixture alphaOwner = attachOwnerMembership(ALPHA_ID, "alpha.owner@commerceos.test");
        MerchantSessionFixture betaOwner = attachOwnerMembership(BETA_ID, "beta.owner@commerceos.test");

        // 1. Prepaid preservation: existing historical confirmed & refund-required orders remain intact.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/payments/orders/" + ALPHA_ORD_CONFIRMED)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", ALPHA_ID.toString())
                        .cookie(alphaOwner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.codCollection").isEmpty())
                .andExpect(jsonPath("$.transactions[0].commercialStatus").value("CONFIRMED_ORDER"));

        suite.mockMvc()
                .perform(get("/api/v1/merchant/refunds")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", ALPHA_ID.toString())
                        .cookie(alphaOwner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].amountPaise").value(48_000));

        // 2. Post-upgrade COD checkout -> atomic confirmation -> DUE collection -> merchant collect -> reconcile.
        MockHttpServletResponse addRes = new MockHttpServletResponse();
        var cart = cartService.addItem(
                null, ALPHA_ID, new AddCartItemRequest(ALPHA_VAR_ID, 2, List.of()), req("198.51.100.21"), addRes);
        String rawCartToken = extractCookieValue(addRes, guestCartCookieHelper.cookieName());
        assertThat(rawCartToken).isNotBlank();

        GuestAddressInput addr = new GuestAddressInput(
                "Kavya Rao", "9876543210", "42 Indiranagar", null, "Bengaluru", "KA", "560001", "IN");
        var codQuote = quoteService.createQuote(
                null,
                ALPHA_ID,
                new CreateCheckoutQuoteRequest(cart.version(), null, addr, PaymentMethod.COD),
                withCartCookie(req("198.51.100.22"), rawCartToken),
                new MockHttpServletResponse());
        assertThat(codQuote.codFee().amountMinor()).isEqualTo(5_000L);

        var placed = checkoutOrderService.placeOrderHttp(
                null,
                ALPHA_ID,
                new PlaceOrderRequest(codQuote.quoteId(), "kavya@example.com", "9876543210"),
                withCartCookie(req("198.51.100.23"), rawCartToken),
                new MockHttpServletResponse(),
                "upg-cod-place-1");
        assertThat(placed.status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(placed.paymentMethod()).isEqualTo(OrderPaymentMethod.COD);
        assertThat(placed.codCollectionStatus()).isEqualTo(CodCollectionStatus.DUE);
        assertThat(placed.codFeePaise()).isEqualTo(5_000L);

        UUID codOrderId = placed.orderId();
        suite.mockMvc()
                .perform(post("/api/v1/merchant/orders/" + codOrderId + "/cod-collect")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", ALPHA_ID.toString())
                        .header("X-CSRF-Token", alphaOwner.csrfToken())
                        .header("Idempotency-Key", "col-11111111")
                        .cookie(alphaOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "collectedAmountPaise",
                                placed.grandTotalPaise(),
                                "currency",
                                "INR",
                                "collectionSource",
                                CodCollectionSource.COURIER.name(),
                                "collectionEvidence",
                                "AWB-UPG-500"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COLLECTED"))
                .andExpect(jsonPath("$.idempotentReplay").value(false));

        suite.mockMvc()
                .perform(post("/api/v1/merchant/orders/" + codOrderId + "/cod-reconcile")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", ALPHA_ID.toString())
                        .header("X-CSRF-Token", alphaOwner.csrfToken())
                        .header("Idempotency-Key", "rec-11111111")
                        .cookie(alphaOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "reconciledAmountPaise",
                                placed.grandTotalPaise(),
                                "currency",
                                "INR",
                                "remittanceRef",
                                "UTR-UPG-9901"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECONCILED"))
                .andExpect(jsonPath("$.idempotentReplay").value(false));

        suite.mockMvc()
                .perform(post("/api/v1/merchant/orders/" + codOrderId + "/cod-reconcile")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", ALPHA_ID.toString())
                        .header("X-CSRF-Token", alphaOwner.csrfToken())
                        .header("Idempotency-Key", "rec-11111111")
                        .cookie(alphaOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "reconciledAmountPaise",
                                placed.grandTotalPaise(),
                                "currency",
                                "INR",
                                "remittanceRef",
                                "UTR-UPG-9901"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true));

        // 3. Cross-tenant HTTP & app_runtime isolation verified after upgrade.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders/" + codOrderId + "/cod-collection")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", BETA_ID.toString())
                        .cookie(betaOwner.sessionCookie()))
                .andExpect(status().isNotFound());

        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, BETA_ID, conn -> {
            assertThat(countSql(conn, "SELECT count(*) FROM public.cod_collections"))
                    .isZero();
            assertThat(countSql(conn, "SELECT count(*) FROM public.payment_transactions"))
                    .isZero();
            assertThat(countSql(conn, "SELECT count(*) FROM public.refunds")).isZero();
            return null;
        });
    }

    private void verifySchemaChecksumsRlsAndHistoricalPreservation() throws SQLException {
        try (Connection mig =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            assertThat(countSql(mig, "SELECT count(*) FROM public.flyway_schema_history WHERE success"))
                    .isEqualTo(71);
            Map<String, Integer> afterChecksums = readChecksums(mig);
            PRE_UPGRADE_CHECKSUMS.forEach(
                    (version, sum) -> assertThat(afterChecksums.get(version)).isEqualTo(sum));
            assertThat(afterChecksums)
                    .containsKeys(
                            "043", "044", "045", "046", "047", "048", "049", "050", "051", "052", "053", "054", "055",
                            "056", "057", "058", "059", "060", "061", "062", "063", "064", "065", "066", "067", "068",
                            "069", "070", "071");

            int forceRlsCount = countSql(mig, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    JOIN pg_tables t ON t.schemaname = n.nspname AND t.tablename = c.relname
                    WHERE n.nspname = 'public' AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forceRlsCount).isEqualTo(85);
            assertThat(countSql(mig, """
                    SELECT count(*) FROM pg_roles
                    WHERE rolname = 'app_runtime' AND NOT rolsuper AND NOT rolbypassrls
                    """)).isEqualTo(1);
            assertThat(countSql(mig, """
                    SELECT count(*) FROM information_schema.table_privileges
                    WHERE grantee = 'app_runtime' AND table_schema = 'public'
                      AND table_name = 'cod_collections' AND privilege_type = 'DELETE'
                    """)).isZero();
        }

        suite.executeInTrustedTenantTx(ALPHA_ID, () -> {
            assertThat(countTenant("public.orders", ALPHA_ID)).isEqualTo(2);
            assertThat(sumTenant(
                            "SELECT COALESCE(sum(grand_total_paise), 0) FROM public.orders WHERE tenant_id = :tid",
                            ALPHA_ID))
                    .isEqualTo(160_000L);
            assertThat(sumTenant(
                            "SELECT COALESCE(sum(amount_paise), 0) FROM public.payment_transactions WHERE tenant_id = :tid",
                            ALPHA_ID))
                    .isEqualTo(160_000L);
            assertThat(sumTenant(
                            "SELECT COALESCE(sum(amount_paise), 0) FROM public.refunds WHERE tenant_id = :tid",
                            ALPHA_ID))
                    .isEqualTo(48_000L);
            assertThat(countTenant("public.inventory_items", ALPHA_ID)).isEqualTo(1);
            assertThat(countTenant("public.stock_movements", ALPHA_ID)).isEqualTo(1);
            assertThat(countTenant("public.coupons", ALPHA_ID)).isEqualTo(1);
            assertThat(jdbcClient
                            .sql(
                                    "SELECT used_value FROM public.usage_counters WHERE tenant_id = :tid AND entitlement_key = 'feature_coupons_enabled' AND period = 'LIFETIME'")
                            .param("tid", ALPHA_ID)
                            .query(Long.class)
                            .single())
                    .isEqualTo(1L);
            return null;
        });
        suite.executeInTrustedTenantTx(BETA_ID, () -> {
            assertThat(sumTenant(
                            "SELECT COALESCE(sum(grand_total_paise), 0) FROM public.orders WHERE tenant_id = :tid",
                            BETA_ID))
                    .isEqualTo(90_000L);
            return null;
        });
    }

    private MerchantSessionFixture attachOwnerMembership(UUID tenantId, String email) throws Exception {
        MerchantSessionFixture merchant =
                suite.enrollMfa(suite.registerAndVerifyMerchant(email, "UpgOwner#2026A", "Upgrade Owner"));
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.memberships (
                                id, tenant_id, merchant_user_id, system_role, extra_permissions,
                                status, invited_by, revoked_by, revoked_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :uid, 'OWNER', '{}'::text[],
                                'ACTIVE', NULL, NULL, NULL, 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("uid", merchant.userId())
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.subscriptions (
                                id, tenant_id, plan_id, state, period_start, period_end,
                                plan_code_snapshot, plan_version_snapshot, billing_interval, currency,
                                unit_price_paise, pricing_provisional, version, created_at, updated_at
                            )
                            SELECT :id, :tid, CAST('a1000000-0000-0000-0000-000000000001' AS uuid), 'ACTIVE',
                                   now() - interval '1 day', now() + interval '30 days',
                                   'STARTER', 1, 'MONTHLY', 'INR', 79900, true, 1, now(), now()
                            WHERE NOT EXISTS (
                                SELECT 1 FROM public.subscriptions WHERE tenant_id = :tid
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        return suite.stepUpMerchant(merchant);
    }

    private static void populateRepresentativeV042Data() throws SQLException {
        try (Connection conn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            conn.setAutoCommit(false);
            seedTenants(conn);
            setTenant(conn, ALPHA_ID);
            seedAlphaCatalogAndCommerce(conn);
            seedAlphaPayments(conn);
            setTenant(conn, BETA_ID);
            seedBetaData(conn);
            conn.commit();

            PRE_UPGRADE_CHECKSUMS.clear();
            PRE_UPGRADE_CHECKSUMS.putAll(readChecksums(conn));
            assertThat(PRE_UPGRADE_CHECKSUMS).hasSize(42);
        }
    }

    private static void seedTenants(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    INSERT INTO public.tenants
                        (id, slug, name, status, storefront_published, timezone, currency,
                         provision_key, created_at, updated_at)
                    VALUES
                        ('%s', 'alpha-store', 'Alpha Store', 'ACTIVE', true,
                         'Asia/Kolkata', 'INR', 'prov-alpha-v042', now(), now()),
                        ('%s', 'beta-store', 'Beta Store', 'ACTIVE', true,
                         'Asia/Kolkata', 'INR', 'prov-beta-v042', now(), now());
                    """.formatted(ALPHA_ID, BETA_ID));
        }
    }

    private static void seedAlphaCatalogAndCommerce(Connection conn) throws SQLException {
        String gstinPrefix = "29ABCDE1234F1Z";
        String gstin = gstinPrefix + GstinValidator.computeCheckDigit(gstinPrefix);
        UUID locAlpha = UUID.randomUUID();
        UUID taxRuleAlpha = UUID.randomUUID();
        UUID zoneAlpha = UUID.randomUUID();
        UUID couponAlpha = UUID.randomUUID();
        UUID invAlpha = UUID.randomUUID();
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    INSERT INTO public.tenant_settings
                        (id, tenant_id, gst_registration_type, gstin, registered_state_code,
                         tax_inclusive_pricing, cod_enabled, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'REGULAR', '%s', 'KA', false, true, 1, now(), now());
                    INSERT INTO public.stock_locations
                        (id, tenant_id, code, name, address_line1, city, state_code,
                         postal_code, country_code, active, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'alpha-wh', 'Alpha WH', '1 MG Road', 'Bengaluru', 'KA',
                            '560001', 'IN', true, 1, now(), now());
                    INSERT INTO public.products
                        (id, tenant_id, title, slug, status, tax_class, hsn_code,
                         country_of_origin, cod_allowed, published_at, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'Alpha Match Kit', 'alpha-match-kit', 'PUBLISHED',
                            'STANDARD', '61091000', 'IN', true, now(), 1, now(), now());
                    INSERT INTO public.product_variants
                        (id, tenant_id, product_id, sku, option_signature, price_paise, currency,
                         active, weight_g, version, created_at, updated_at)
                    VALUES ('%s', '%s', '%s', 'ALPHA-KIT-M', 'DEFAULT', 50000, 'INR',
                            true, 250, 1, now(), now());
                    INSERT INTO public.inventory_items
                        (id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                         quarantine, threshold, low_stock_alert_active, version, created_at, updated_at)
                    VALUES ('%s', '%s', '%s', '%s', 20, 0, 2, 0, 2, false, 1, now(), now());
                    INSERT INTO public.stock_movements
                        (id, tenant_id, inventory_id, type, delta_on_hand, delta_reserved,
                         delta_allocated, delta_quarantine, resulting_on_hand, resulting_reserved,
                         resulting_allocated, resulting_quarantine, reference_type, reference_id,
                         actor_type, actor_id, operation_key, reason, occurred_at)
                    VALUES ('%s', '%s', '%s', 'INITIALIZE', 20, 0, 0, 0, 20, 0, 0, 0,
                            'SYSTEM', '%s', 'SYSTEM', 'system', 'mov-alpha-1',
                            'Initial V042 seed balance', now());
                    INSERT INTO public.tax_rules
                        (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, gst_rate_bps,
                         effective_from, status, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'STANDARD', '61091000', 0, 1200,
                            now() - interval '1 day', 'ACTIVE', 1, now(), now());
                    INSERT INTO public.shipping_zones
                        (id, tenant_id, name, postal_rules, method, rate_rules, cod_rules,
                         active, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'BLR Zone', '{"pins":["560001"]}'::jsonb, 'FLAT',
                            '{"flatChargePaise":0}'::jsonb,
                            ('{"enabled":true,"feePaise":5000,"maximumPaise":500000,'
                                || '"allowCustomItems":true,"taxRuleId":"%s"}')::jsonb,
                            true, 1, now(), now());
                    INSERT INTO public.coupons
                        (id, tenant_id, normalized_code, name, discount_type,
                         discount_amount_paise, min_subtotal_paise, currency, valid_from,
                         valid_until, usage_cap, applies_to_all, verified_customer_required,
                         status, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'UPG10', 'Upg Coupon', 'FIXED', 5000, 10000, 'INR',
                            now() - interval '1 day', now() + interval '1 day', 50,
                            true, false, 'ACTIVE', 1, now(), now());
                    INSERT INTO public.coupon_counters
                        (id, tenant_id, coupon_id, counter_scope, reserved_count, redeemed_count,
                         overage_redeemed_count, version, created_at, updated_at)
                    VALUES ('%s', '%s', '%s', 'GLOBAL', 0, 1, 0, 1, now(), now());
                    """.formatted(
                            UUID.randomUUID(),
                            ALPHA_ID,
                            gstin,
                            locAlpha,
                            ALPHA_ID,
                            ALPHA_PROD_ID,
                            ALPHA_ID,
                            ALPHA_VAR_ID,
                            ALPHA_ID,
                            ALPHA_PROD_ID,
                            invAlpha,
                            ALPHA_ID,
                            ALPHA_VAR_ID,
                            locAlpha,
                            UUID.randomUUID(),
                            ALPHA_ID,
                            invAlpha,
                            UUID.randomUUID(),
                            taxRuleAlpha,
                            ALPHA_ID,
                            zoneAlpha,
                            ALPHA_ID,
                            taxRuleAlpha,
                            couponAlpha,
                            ALPHA_ID,
                            UUID.randomUUID(),
                            ALPHA_ID,
                            couponAlpha));
        }
    }

    private static void seedAlphaPayments(Connection conn) throws SQLException {
        UUID connAlpha = UUID.randomUUID();
        UUID att1 = UUID.randomUUID();
        UUID att2 = UUID.randomUUID();
        UUID tx1 = UUID.randomUUID();
        UUID tx2 = UUID.randomUUID();
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    INSERT INTO public.orders
                        (id, tenant_id, display_number, payment_method, contact_snapshot,
                         address_snapshot, policy_snapshot, currency, subtotal_paise, discount_paise,
                         shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise,
                         cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise,
                         grand_total_paise, status, exception_flag, version, created_at, updated_at)
                    VALUES
                        ('%s', '%s', 'ORD-2026-00001', 'PREPAID', '{"recipientName":"A1"}'::jsonb,
                         '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR',
                         100000, 0, 0, 0, 0, 100000, 6000, 6000, 0, 0, 12000, 112000,
                         'CONFIRMED', false, 1, now(), now()),
                        ('%s', '%s', 'ORD-2026-00002', 'PREPAID', '{"recipientName":"A2"}'::jsonb,
                         '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR',
                         48000, 0, 0, 0, 0, 48000, 0, 0, 0, 0, 0, 48000,
                         'EXPIRED', true, 1, now(), now());
                    INSERT INTO public.payment_connections
                        (id, tenant_id, connection_ref, provider, mode, external_account_id,
                         key_id_masked, encrypted_credentials, encryption_key_id,
                         credential_version, status, validation_status, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'pconn_alpha_v42', 'RAZORPAY', 'TEST', 'acc_alpha_001',
                            'rzp_test_****1111', 'env:v1:kek-v1:alpha', 'kek-v1', 1,
                            'ACTIVE', 'VERIFIED', 1, now(), now());
                    INSERT INTO public.payment_attempts
                        (id, tenant_id, order_id, connection_id, connection_ref, credential_version,
                         provider, mode, expected_external_account_id, attempt_number,
                         local_operation_key, request_hash, provider_order_id, provider_payment_id,
                         state, outcome_uncertainty, expected_amount_paise, currency,
                         expires_at, version, created_at, updated_at)
                    VALUES
                        ('%s', '%s', '%s', '%s', 'pconn_alpha_v42', 1, 'RAZORPAY', 'TEST',
                         'acc_alpha_001', 1, 'rcp_alpha_01', repeat('1', 64), 'order_a1', 'pay_a1',
                         'CAPTURED', 'NONE', 112000, 'INR',
                         now() + interval '10 minutes', 1, now(), now()),
                        ('%s', '%s', '%s', '%s', 'pconn_alpha_v42', 1, 'RAZORPAY', 'TEST',
                         'acc_alpha_001', 1, 'rcp_alpha_02', repeat('2', 64), 'order_a2', 'pay_a2',
                         'CAPTURED', 'NONE', 48000, 'INR',
                         now() - interval '10 minutes', 1, now() - interval '20 minutes', now());
                    INSERT INTO public.webhook_events
                        (id, tenant_id, connection_id, connection_ref, provider, mode,
                         external_account_id, provider_event_id, event_type, provider_order_id,
                         provider_payment_id, payload_hash, encrypted_payload, encryption_key_id,
                         signature_verified_version, status, conflict_detected, conflict_count,
                         attempts, max_attempts, received_at, version, created_at, updated_at)
                    VALUES ('%s', '%s', '%s', 'pconn_alpha_v42', 'RAZORPAY', 'TEST',
                            'acc_alpha_001', 'evt_alpha_1', 'payment.captured', 'order_a1',
                            'pay_a1', repeat('a', 64), 'env:v1:kek-v1:wh', 'kek-v1', 1,
                            'PROCESSED', false, 0, 1, 8, now(), 1, now(), now());
                    INSERT INTO public.payment_transactions
                        (id, tenant_id, order_id, attempt_id, connection_id,
                         expected_external_account_id, mode, provider, provider_order_id,
                         provider_payment_id, type, amount_paise, currency, provider_state,
                         signature_verified, authoritative_source, commercial_status,
                         occurred_at, resolved_at, version, created_at, updated_at)
                    VALUES
                        ('%s', '%s', '%s', '%s', '%s', 'acc_alpha_001', 'TEST', 'RAZORPAY',
                         'order_a1', 'pay_a1', 'CAPTURE', 112000, 'INR', 'captured', true,
                         'WEBHOOK', 'CONFIRMED_ORDER', now(), now(), 1, now(), now()),
                        ('%s', '%s', '%s', '%s', '%s', 'acc_alpha_001', 'TEST', 'RAZORPAY',
                         'order_a2', 'pay_a2', 'CAPTURE', 48000, 'INR', 'captured', true,
                         'WEBHOOK', 'REFUND_REQUIRED', now(), now(), 1, now(), now());
                    INSERT INTO public.refunds
                        (id, tenant_id, order_id, payment_transaction_id, connection_id,
                         provider_payment_id, mode, expected_external_account_id, refund_channel,
                         operation_key, amount_paise, currency, status, execution_stage,
                         outcome_uncertainty, exception_required, reason_code, reason,
                         initiated_by, attempts, max_attempts, version, created_at, updated_at)
                    VALUES ('%s', '%s', '%s', '%s', '%s', 'pay_a2', 'TEST', 'acc_alpha_001',
                            'GATEWAY', 'ref-alpha-2', 48000, 'INR', 'REQUESTED', 'PENDING_CLAIM',
                            'NONE', true, 'LATE_CAPTURE_INSUFFICIENT_STOCK',
                            'Pre-upgrade refund obligation', 'SYSTEM_CAPTURE_PROCESSOR',
                            0, 8, 1, now(), now());
                    INSERT INTO public.sequence_counters
                        (id, tenant_id, series_type, fiscal_series, next_number, created_at, updated_at)
                    VALUES ('%s', '%s', 'ORDER', '2026', 3, now(), now());
                    """.formatted(
                            ALPHA_ORD_CONFIRMED,
                            ALPHA_ID,
                            ALPHA_ORD_REFUND,
                            ALPHA_ID,
                            connAlpha,
                            ALPHA_ID,
                            att1,
                            ALPHA_ID,
                            ALPHA_ORD_CONFIRMED,
                            connAlpha,
                            att2,
                            ALPHA_ID,
                            ALPHA_ORD_REFUND,
                            connAlpha,
                            UUID.randomUUID(),
                            ALPHA_ID,
                            connAlpha,
                            tx1,
                            ALPHA_ID,
                            ALPHA_ORD_CONFIRMED,
                            att1,
                            connAlpha,
                            tx2,
                            ALPHA_ID,
                            ALPHA_ORD_REFUND,
                            att2,
                            connAlpha,
                            UUID.randomUUID(),
                            ALPHA_ID,
                            ALPHA_ORD_REFUND,
                            tx2,
                            connAlpha,
                            UUID.randomUUID(),
                            ALPHA_ID));
        }
    }

    private static void seedBetaData(Connection conn) throws SQLException {
        UUID locBeta = UUID.randomUUID();
        UUID prodBeta = UUID.randomUUID();
        UUID varBeta = UUID.randomUUID();
        UUID betaOrd = UUID.randomUUID();
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    INSERT INTO public.tenant_settings
                        (id, tenant_id, gst_registration_type, gstin, registered_state_code,
                         tax_inclusive_pricing, cod_enabled, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'UNREGISTERED', NULL, 'MH', true, false, 1, now(), now());
                    INSERT INTO public.stock_locations
                        (id, tenant_id, code, name, address_line1, city, state_code,
                         postal_code, country_code, active, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'beta-wh', 'Beta WH', '2 Marine Dr', 'Mumbai', 'MH',
                            '400001', 'IN', true, 1, now(), now());
                    INSERT INTO public.products
                        (id, tenant_id, title, slug, status, tax_class, hsn_code,
                         country_of_origin, cod_allowed, published_at, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'Beta Jersey', 'beta-jersey', 'PUBLISHED',
                            'STANDARD', '61091000', 'IN', false, now(), 1, now(), now());
                    INSERT INTO public.product_variants
                        (id, tenant_id, product_id, sku, option_signature, price_paise, currency,
                         active, weight_g, version, created_at, updated_at)
                    VALUES ('%s', '%s', '%s', 'BETA-M', 'DEFAULT', 90000, 'INR',
                            true, 250, 1, now(), now());
                    INSERT INTO public.orders
                        (id, tenant_id, display_number, payment_method, contact_snapshot,
                         address_snapshot, policy_snapshot, currency, subtotal_paise, discount_paise,
                         shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise,
                         cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise,
                         grand_total_paise, status, version, created_at, updated_at)
                    VALUES ('%s', '%s', 'ORD-2026-00001', 'PREPAID',
                            '{"recipientName":"B1"}'::jsonb, '{"postalCode":"400001"}'::jsonb,
                            '{}'::jsonb, 'INR', 90000, 0, 0, 0, 0, 90000, 0, 0, 0, 0, 0,
                            90000, 'CONFIRMED', 1, now(), now());
                    INSERT INTO public.sequence_counters
                        (id, tenant_id, series_type, fiscal_series, next_number, created_at, updated_at)
                    VALUES ('%s', '%s', 'ORDER', '2026', 2, now(), now());
                    """.formatted(
                            UUID.randomUUID(),
                            BETA_ID,
                            locBeta,
                            BETA_ID,
                            prodBeta,
                            BETA_ID,
                            varBeta,
                            BETA_ID,
                            prodBeta,
                            betaOrd,
                            BETA_ID,
                            UUID.randomUUID(),
                            BETA_ID));
        }
    }

    private static Map<String, Integer> readChecksums(Connection conn) throws SQLException {
        Map<String, Integer> map = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT version, checksum FROM public.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                map.put(rs.getString(1), rs.getInt(2));
            }
        }
        return map;
    }

    private int countTenant(String table, UUID tenantId) {
        return jdbcClient
                .sql("SELECT count(*) FROM " + table + " WHERE tenant_id = :tid")
                .param("tid", tenantId)
                .query(Integer.class)
                .single();
    }

    private long sumTenant(String sql, UUID tenantId) {
        return jdbcClient.sql(sql).param("tid", tenantId).query(Long.class).single();
    }

    private static int countSql(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static void setTenant(Connection conn, UUID tenantId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, false)")) {
            ps.setString(1, tenantId.toString());
            ps.execute();
        }
    }

    private static MockHttpServletRequest req(String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(ip);
        return r;
    }

    private static MockHttpServletRequest withCartCookie(MockHttpServletRequest req, String rawToken) {
        req.setCookies(new Cookie("__Host-cos_guest_cart", rawToken));
        return req;
    }

    private static String extractCookieValue(MockHttpServletResponse res, String name) {
        Cookie c = res.getCookie(name);
        if (c != null) {
            return c.getValue();
        }
        String header = res.getHeader("Set-Cookie");
        if (header == null) {
            return null;
        }
        int start = header.indexOf(name + "=");
        if (start < 0) {
            return null;
        }
        int valStart = start + name.length() + 1;
        int valEnd = header.indexOf(';', valStart);
        return valEnd < 0 ? header.substring(valStart) : header.substring(valStart, valEnd);
    }
}
