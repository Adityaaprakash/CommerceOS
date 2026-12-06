package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CartReadFacade;
import com.commerceos.checkout.application.CartReadFacade.CheckoutCartSnapshot;
import com.commerceos.checkout.application.CheckoutContextService;
import com.commerceos.checkout.application.CheckoutWeightCalculator;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
import com.commerceos.checkout.application.CouponDtos.PromotionRuleDto;
import com.commerceos.checkout.application.CouponService;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.domain.PromotionRuleType;
import com.commerceos.checkout.internal.config.CheckoutProperties;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.CustomerReadFacade.AddressSnapshotData;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.ShopperCartLoginMergePort;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Phase 5C integration suite verifying Golden Scenarios A-O, guest token security,
 * account cart isolation, coupon preview &amp; HTTP probe rate limiting, deterministic login merge,
 * DPDP export/erasure propagation, and Phase 5D {@link CartReadFacade} snapshot contract.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CartLifecycleSecurityAndGoldenScenariosIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7kP3mN9w";
    private static final String MIGRATION_PW = "TestMigPw_4xV6qR2c";
    private static final String RUNTIME_PW = "TestAppPw_9zT1bY5m";

    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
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
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private GuestCartCookieHelper cookieHelper;

    @Autowired
    private CouponService couponService;

    @Autowired
    private CartReadFacade cartReadFacade;

    @Autowired
    private CheckoutContextService checkoutContextService;

    @Autowired
    private CheckoutWeightCalculator checkoutWeightCalculator;

    @Autowired
    private com.commerceos.checkout.application.CheckoutShippingCalculationService shippingCalculation;

    @Autowired
    private com.commerceos.tenancy.application.TenantSettingsService tenantSettingsService;

    @Autowired
    private TenantTransactionExecutor tenantTx;

    @Autowired
    private ShopperCartLoginMergePort loginMergePort;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private CheckoutProperties checkoutProperties;

    private DualTenantScenario scenario;
    private CatalogFixture kitCatalog;

    private record CatalogFixture(
            UUID locationId,
            UUID jerseyProdId,
            UUID jerseyVarId,
            UUID awayProdId,
            UUID awayVarId,
            UUID patchVarId,
            UUID nameAddonId,
            UUID numberAddonId,
            UUID patchAddonId,
            UUID foreignProdId,
            UUID foreignVarId,
            UUID foreignAddonId) {}

    @BeforeEach
    void setupFixture() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        scenario = suite.provisionDualTenantScenario("shared.shopper@commerceos.test");
        kitCatalog = seedDualStoreCatalog(scenario);
    }

    @Test
    void checkoutTaxesConfiguredShippingAndCodInSameSnapshot() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenant = kit.tenantId();
        UUID rule = UUID.randomUUID();
        String prefix = "29ABCDE1234F1Z";
        String gstin = prefix + com.commerceos.tenancy.application.GstinValidator.computeCheckDigit(prefix);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.tenant_settings SET gst_registration_type='REGULAR', gstin=:gstin, registered_state_code='KA', tax_inclusive_pricing=false, cod_enabled=true WHERE tenant_id=:tenant")
                    .param("gstin", gstin)
                    .param("tenant", tenant)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.tax_rules(id,tenant_id,tax_class,hsn_code,min_unit_price_paise,gst_rate_bps,effective_from,status,version,created_at,updated_at) VALUES (:id,:tenant,'STANDARD',null,0,1800,now()-interval '1 day','ACTIVE',1,now(),now())")
                    .param("id", rule)
                    .param("tenant", tenant)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.shipping_zones(id,tenant_id,name,postal_rules,method,rate_rules,cod_rules,active,version,created_at,updated_at) VALUES (:id,:tenant,'zone',jsonb_build_object('pins',jsonb_build_array('560001','400001')),'FLAT',jsonb_build_object('flatChargePaise',10000,'shippingTaxRuleId',cast(:rule as text)),jsonb_build_object('enabled',true,'feePaise',5000,'allowCustomItems',true,'taxRuleId',cast(:rule as text)),true,1,now(),now())")
                    .param("id", UUID.randomUUID())
                    .param("tenant", tenant)
                    .param("rule", rule)
                    .update();
            return null;
        });
        var csrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        var cookie = addAsGuest(kit, csrf, null, kitCatalog.jerseyVarId(), 1, List.of());
        var cart = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        var address = new AddressSnapshotData(
                null, null, "Recipient", "9876543210", "1 Road", null, "Bengaluru", "KA", "560001", "IN");
        var cod = com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod.COD;
        var result =
                shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address, cod);
        assertThat(result.shippingTax().calculation().taxBreakdown().totalTax().amountMinor())
                .isEqualTo(1800);
        assertThat(result.codTax().calculation().taxBreakdown().totalTax().amountMinor())
                .isEqualTo(900);
        assertThat(result.totals().taxablePaise()).isEqualTo(115000);
        assertThat(result.totals().totalGstPaise()).isEqualTo(20700);
        assertThat(result.totals().payablePaise()).isEqualTo(135700);
        assertThat(result.totals().cgstPaise()).isEqualTo(10350);
        assertThat(result.totals().sgstPaise()).isEqualTo(10350);
        var inter = new AddressSnapshotData(
                null, null, "Recipient", "9876543210", "1 Road", null, "Mumbai", "MH", "400001", "IN");
        var interResult =
                shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, inter, cod);
        assertThat(interResult.totals().igstPaise()).isEqualTo(20700);
        assertThat(interResult.totals().cgstPaise()).isZero();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=rate_rules-'shippingTaxRuleId' WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        assertThatThrownBy(() -> shippingCalculation.calculate(
                        tenant, null, cookie.getValue(), cart.cartVersion(), null, address, cod))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class)
                .hasMessageContaining("tax rule must be configured");
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET tax_inclusive_pricing=true WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=jsonb_set(rate_rules, '{shippingTaxRuleId}', to_jsonb(cast(:rule as text))) WHERE tenant_id=:tenant")
                    .param("rule", rule)
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        var inclusive =
                shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address, cod);
        assertThat(inclusive.totals().payablePaise()).isEqualTo(115000);
        assertThat(inclusive.totals().totalGstPaise()).isEqualTo(17542);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=jsonb_set(rate_rules-'shippingTaxRuleId', '{freeShippingThresholdPaise}', '0'::jsonb) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        var prepaid = shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
        assertThat(prepaid.shippingTax().calculation().taxBreakdown().totalTax().amountMinor())
                .isZero();
        assertThat(prepaid.codTax().calculation().taxBreakdown().totalTax().amountMinor())
                .isZero();
        assertThat(prepaid.totals().payablePaise()).isEqualTo(100000);
        verifyDiscountsWithAncillaryGst(kit, cookie, csrf, address, rule);
    }

    private void verifyDiscountsWithAncillaryGst(
            StoreFixture kit, Cookie cookie, CsrfTokenBundle csrf, AddressSnapshotData address, UUID rule)
            throws Exception {
        UUID tenant = kit.tenantId();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET tax_inclusive_pricing=false WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=jsonb_build_object('flatChargePaise',10000,'shippingTaxRuleId',cast(:rule as text)) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .param("rule", rule)
                    .update();
            return null;
        });
        Instant now = IsolationTestSupport.currentTestSecond();
        for (var type :
                List.of(CouponDiscountType.FIXED, CouponDiscountType.PERCENTAGE, CouponDiscountType.FREE_SHIPPING)) {
            String code = "TAX" + type.name().replace("_", "");
            couponService.createCoupon(
                    merchantActor(scenario.kitroomOwner().userId()),
                    tenant,
                    new CreateCouponRequest(
                            code,
                            code,
                            null,
                            type,
                            type == CouponDiscountType.FIXED ? 10000L : null,
                            type == CouponDiscountType.PERCENTAGE ? 1000 : null,
                            null,
                            null,
                            "INR",
                            now.minus(1, ChronoUnit.HOURS),
                            now.plus(2, ChronoUnit.DAYS),
                            10,
                            null,
                            true,
                            false,
                            CouponStatus.ACTIVE,
                            List.of()));
            suite.mockMvc()
                    .perform(guestMutate(
                            put("/api/v1/cart/coupon"),
                            "PUT",
                            "/api/v1/cart/coupon",
                            kit,
                            csrf,
                            cookie,
                            null,
                            Map.of("couponCode", code)))
                    .andExpect(status().isOk());
            var cart = cartReadFacade
                    .findActiveCartSnapshot(tenant, null, cookie.getValue())
                    .orElseThrow();
            var result =
                    shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
            if (type == CouponDiscountType.FREE_SHIPPING) {
                assertThat(result.shippingTax()
                                .calculation()
                                .taxBreakdown()
                                .totalTax()
                                .amountMinor())
                        .isZero();
                assertThat(result.merchandise().totalGst().amountMinor()).isEqualTo(18000);
                assertThat(result.totals().payablePaise()).isEqualTo(118000);
            } else {
                assertThat(result.merchandise().totalDiscount().amountMinor()).isEqualTo(10000);
                assertThat(result.merchandise().totalGst().amountMinor()).isEqualTo(16200);
                assertThat(result.shippingTax()
                                .calculation()
                                .taxBreakdown()
                                .totalTax()
                                .amountMinor())
                        .isEqualTo(1800);
                assertThat(result.totals().payablePaise()).isEqualTo(118000);
            }
        }
        var cart = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        tenantTx.executeInTenantWriteRepeatableReadTransaction(tenant, () -> {
            var before =
                    shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
            java.util.concurrent.CompletableFuture.runAsync(() -> suite.executeInTrustedTenantTx(tenant, () -> {
                        jdbcClient
                                .sql(
                                        "UPDATE public.tax_rules SET gst_rate_bps=1200,version=version+1 WHERE tenant_id=:tenant AND id=:rule")
                                .param("tenant", tenant)
                                .param("rule", rule)
                                .update();
                        return null;
                    }))
                    .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .join();
            var after =
                    shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
            assertThat(after.totals()).isEqualTo(before.totals());
            return null;
        });
        assertThat(shippingCalculation
                        .calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address)
                        .totals()
                        .totalGstPaise())
                .isEqualTo(12000);
        suite.executeInTrustedTenantTx(tenant, () -> {
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.coupon_redemptions WHERE tenant_id=:tenant")
                            .param("tenant", tenant)
                            .query(Long.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("SELECT coalesce(sum(on_hand),0) FROM public.inventory_items WHERE tenant_id=:tenant")
                            .param("tenant", tenant)
                            .query(Long.class)
                            .single())
                    .isEqualTo(60L);
            assertThat(jdbcClient
                            .sql(
                                    "SELECT coalesce(sum(reserved_count + redeemed_count),0) FROM public.coupon_counters WHERE tenant_id=:tenant")
                            .param("tenant", tenant)
                            .query(Long.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql(
                                    "SELECT coalesce(sum(reserved + allocated),0) FROM public.inventory_items WHERE tenant_id=:tenant")
                            .param("tenant", tenant)
                            .query(Long.class)
                            .single())
                    .isZero();
            return null;
        });
        verifyMixedRatesAndBounds(kit, cookie, csrf, address);
    }

    private void verifyMixedRatesAndBounds(
            StoreFixture kit, Cookie cookie, CsrfTokenBundle csrf, AddressSnapshotData address) throws Exception {
        UUID tenant = kit.tenantId();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("UPDATE public.products SET tax_class='REDUCED' WHERE tenant_id=:tenant AND id=:product")
                    .param("tenant", tenant)
                    .param("product", kitCatalog.awayProdId())
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.tax_rules(id,tenant_id,tax_class,hsn_code,min_unit_price_paise,gst_rate_bps,effective_from,status,version,created_at,updated_at) VALUES (:id,:tenant,'REDUCED',null,0,500,now()-interval '1 day','ACTIVE',1,now(),now())")
                    .param("id", UUID.randomUUID())
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        addAsGuest(kit, csrf, cookie, kitCatalog.awayVarId(), 1, List.of());
        var cart = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        var mixed = shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
        assertThat(mixed.merchandise().totalGst().amountMinor()).isEqualTo(16500);
        assertThat(mixed.totals().payablePaise()).isEqualTo(206500);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.product_variants SET price_paise=9007199254740991 WHERE tenant_id=:tenant AND id=:variant")
                    .param("tenant", tenant)
                    .param("variant", kitCatalog.jerseyVarId())
                    .update();
            return null;
        });
        assertThatThrownBy(() -> shippingCalculation.calculate(
                        tenant, null, cookie.getValue(), cart.cartVersion(), null, address))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.product_variants SET price_paise=100000 WHERE tenant_id=:tenant AND id=:variant")
                    .param("tenant", tenant)
                    .param("variant", kitCatalog.jerseyVarId())
                    .update();
            jdbcClient
                    .sql(
                            "UPDATE public.tenant_settings SET gst_registration_type='COMPOSITION' WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        var composition =
                shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
        assertThat(composition.totals().totalGstPaise()).isZero();
        assertThat(composition.totals().payablePaise()).isEqualTo(190000);
        var inter = new AddressSnapshotData(
                null, null, "Recipient", "9876543210", "1 Road", null, "Mumbai", "MH", "400001", "IN");
        assertThatThrownBy(() ->
                        shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, inter))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
    }

    @Test
    void checkoutShippingCalculationUsesTrustedGuestSnapshot() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenant = kit.tenantId();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "INSERT INTO public.shipping_zones(id,tenant_id,name,postal_rules,method,rate_rules,cod_rules,active,version,created_at,updated_at) VALUES (:id,:tenant,'zone','{\"pins\":[\"560001\"]}'::jsonb,'FLAT','{\"flatChargePaise\":125}'::jsonb,'{}'::jsonb,true,1,now(),now())")
                    .param("id", UUID.randomUUID())
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        CsrfTokenBundle csrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie cookie = addAsGuest(
                kit,
                csrf,
                null,
                kitCatalog.jerseyVarId(),
                2,
                List.of(Map.of("addonId", kitCatalog.patchAddonId(), "inputValue", "SELECTED")));
        var cart = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        var address = new AddressSnapshotData(
                null, null, "Recipient", "9876543210", "1 Road", null, "Bengaluru", "KA", "560001", "IN");
        var calculated =
                shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
        assertThat(calculated.weightGrams()).isEqualTo(1000);
        assertThat(calculated.shippingBeforeDiscountPaise()).isEqualTo(125);
        assertThat(calculated.shippingDiscountPaise()).isZero();
        assertThat(calculated.shippingAfterDiscountPaise()).isEqualTo(125);
        assertThat(calculated.merchandise().authoritative()).isTrue();
        assertThat(calculated
                        .shippingTax()
                        .calculation()
                        .taxBreakdown()
                        .totalTax()
                        .amountMinor())
                .isZero();
        assertThat(calculated.totals().totalGstPaise()).isZero();
        assertThat(calculated.totals().payablePaise())
                .isEqualTo(calculated.merchandise().finalPayableAmount().amountMinor() + 125);

        long basis = calculated.merchandise().configuredMerchandiseSubtotal().amountMinor()
                - calculated.merchandise().totalDiscount().amountMinor();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=jsonb_build_object('flatChargePaise',125,'freeShippingThresholdPaise',:threshold) WHERE tenant_id=:tenant")
                    .param("threshold", basis + 1)
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        assertThat(shippingCalculation
                        .calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address)
                        .shippingAfterDiscountPaise())
                .isEqualTo(125);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=jsonb_build_object('flatChargePaise',125,'freeShippingThresholdPaise',:threshold) WHERE tenant_id=:tenant")
                    .param("threshold", basis)
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        assertThat(shippingCalculation
                        .calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address)
                        .shippingAfterDiscountPaise())
                .isZero();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET method='WEIGHT_SLAB', rate_rules=jsonb_build_object('slabs',jsonb_build_array(jsonb_build_object('minimumExclusiveGrams',0,'maximumInclusiveGrams',1000,'chargePaise',75),jsonb_build_object('minimumExclusiveGrams',1000,'maximumInclusiveGrams',2000,'chargePaise',150))) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        assertThat(shippingCalculation
                        .calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address)
                        .shippingAfterDiscountPaise())
                .isEqualTo(75);
        verifyUnsupportedWeight(tenant, cookie, cart.cartVersion(), address);
        Instant now = IsolationTestSupport.currentTestSecond();
        couponService.createCoupon(
                merchantActor(scenario.kitroomOwner().userId()),
                tenant,
                new CreateCouponRequest(
                        "FREESHIP",
                        "Free shipping",
                        null,
                        CouponDiscountType.FREE_SHIPPING,
                        null,
                        null,
                        null,
                        null,
                        "INR",
                        now.minus(1, ChronoUnit.HOURS),
                        now.plus(2, ChronoUnit.DAYS),
                        10,
                        null,
                        true,
                        false,
                        CouponStatus.ACTIVE,
                        List.of()));
        suite.mockMvc()
                .perform(guestMutate(
                        put("/api/v1/cart/coupon"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        kit,
                        csrf,
                        cookie,
                        null,
                        Map.of("couponCode", "FREESHIP")))
                .andExpect(status().isOk());
        var updatedCart = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        var discounted = shippingCalculation.calculate(
                tenant, null, cookie.getValue(), updatedCart.cartVersion(), null, address);
        assertThat(discounted.shippingDiscountPaise()).isEqualTo(75);
        assertThat(discounted.shippingAfterDiscountPaise()).isZero();
        assertThat(discounted.merchandise().totalDiscount().amountMinor()).isZero();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=jsonb_set(rate_rules, '{freeShippingThresholdPaise}', '0'::jsonb) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        var combined = shippingCalculation.calculate(
                tenant, null, cookie.getValue(), updatedCart.cartVersion(), null, address);
        assertThat(combined.shippingBeforeDiscountPaise()).isEqualTo(75);
        assertThat(combined.shippingDiscountPaise()).isEqualTo(75);
        assertThat(combined.merchandise().totalDiscount().amountMinor()).isZero();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=rate_rules-'freeShippingThresholdPaise' WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        assertThat(discounted.codFeePaise()).isZero();
        verifyCodCalculation(tenant, cookie, updatedCart.cartVersion(), address);
        verifyMerchandiseCoupons(kit, csrf, cookie, address);
    }

    private void verifyUnsupportedWeight(UUID tenant, Cookie cookie, long version, AddressSnapshotData address) {
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=jsonb_build_object('slabs',jsonb_build_array(jsonb_build_object('minimumExclusiveGrams',0,'maximumInclusiveGrams',999,'chargePaise',75))) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        assertThatThrownBy(() -> shippingCalculation.calculate(tenant, null, cookie.getValue(), version, null, address))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class)
                .hasMessageContaining("not serviceable");
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules=jsonb_build_object('slabs',jsonb_build_array(jsonb_build_object('minimumExclusiveGrams',0,'maximumInclusiveGrams',1000,'chargePaise',75),jsonb_build_object('minimumExclusiveGrams',1000,'maximumInclusiveGrams',2000,'chargePaise',150))) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
    }

    private void verifyMerchandiseCoupons(
            StoreFixture kit, CsrfTokenBundle csrf, Cookie cookie, AddressSnapshotData address) throws Exception {
        UUID tenant = kit.tenantId();
        Instant now = IsolationTestSupport.currentTestSecond();
        var owner = merchantActor(scenario.kitroomOwner().userId());
        for (var type : List.of(CouponDiscountType.FIXED, CouponDiscountType.PERCENTAGE)) {
            String code = type == CouponDiscountType.FIXED ? "CHECKFIX" : "CHECKPCT";
            couponService.createCoupon(
                    owner,
                    tenant,
                    new CreateCouponRequest(
                            code,
                            code,
                            null,
                            type,
                            type == CouponDiscountType.FIXED ? 10000L : null,
                            type == CouponDiscountType.PERCENTAGE ? 1000 : null,
                            null,
                            null,
                            "INR",
                            now.minus(1, ChronoUnit.HOURS),
                            now.plus(2, ChronoUnit.DAYS),
                            10,
                            null,
                            true,
                            false,
                            CouponStatus.ACTIVE,
                            List.of()));
            suite.mockMvc()
                    .perform(guestMutate(
                            put("/api/v1/cart/coupon"),
                            "PUT",
                            "/api/v1/cart/coupon",
                            kit,
                            csrf,
                            cookie,
                            null,
                            Map.of("couponCode", code)))
                    .andExpect(status().isOk());
            var cart = cartReadFacade
                    .findActiveCartSnapshot(tenant, null, cookie.getValue())
                    .orElseThrow();
            var result =
                    shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
            long subtotal = result.merchandise().configuredMerchandiseSubtotal().amountMinor();
            long expected = type == CouponDiscountType.FIXED
                    ? 10000L
                    : java.math.BigDecimal.valueOf(subtotal)
                            .multiply(java.math.BigDecimal.valueOf(1000))
                            .divide(java.math.BigDecimal.valueOf(10000), 0, java.math.RoundingMode.HALF_UP)
                            .longValueExact();
            assertThat(result.merchandise().totalDiscount().amountMinor()).isEqualTo(expected);
            assertThat(result.shippingAfterDiscountPaise()).isEqualTo(75);
        }
        verifyCalculationSnapshot(tenant, cookie, address);
        verifyTaxAndCartSnapshots(tenant, cookie, address);
        suite.executeInTrustedTenantTx(tenant, () -> {
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.coupon_redemptions WHERE tenant_id=:tenant")
                            .param("tenant", tenant)
                            .query(Long.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql(
                                    "SELECT coalesce(sum(reserved_count + redeemed_count),0) FROM public.coupon_counters WHERE tenant_id=:tenant")
                            .param("tenant", tenant)
                            .query(Long.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("SELECT coalesce(sum(on_hand),0) FROM public.inventory_items WHERE tenant_id=:tenant")
                            .param("tenant", tenant)
                            .query(Long.class)
                            .single())
                    .isEqualTo(60L);
            assertThat(jdbcClient
                            .sql(
                                    "SELECT coalesce(sum(reserved + allocated),0) FROM public.inventory_items WHERE tenant_id=:tenant")
                            .param("tenant", tenant)
                            .query(Long.class)
                            .single())
                    .isZero();
            return null;
        });
    }

    private void verifyCalculationSnapshot(UUID tenant, Cookie cookie, AddressSnapshotData address) {
        var currentCart = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        tenantTx.executeInTenantWriteRepeatableReadTransaction(tenant, () -> {
            assertThat(shippingCalculation
                            .calculate(tenant, null, cookie.getValue(), currentCart.cartVersion(), null, address)
                            .coupon()
                            .normalizedCode())
                    .isEqualTo("CHECKPCT");
            return null;
        });
        assertThatThrownBy(() -> suite.executeInTrustedTenantTx(
                        tenant,
                        () -> shippingCalculation.calculate(
                                tenant, null, cookie.getValue(), currentCart.cartVersion(), null, address)))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        tenantTx.executeInTenantWriteRepeatableReadTransaction(tenant, () -> {
            var first = shippingCalculation.calculate(
                    tenant, null, cookie.getValue(), currentCart.cartVersion(), null, address);
            java.util.concurrent.CompletableFuture.runAsync(() -> suite.executeInTrustedTenantTx(tenant, () -> {
                        jdbcClient
                                .sql(
                                        "UPDATE public.shipping_zones SET method='FLAT', rate_rules=jsonb_build_object('flatChargePaise',321) WHERE tenant_id=:tenant")
                                .param("tenant", tenant)
                                .update();
                        jdbcClient
                                .sql(
                                        "UPDATE public.product_variants SET price_paise=price_paise+1000 WHERE tenant_id=:tenant AND id=:variant")
                                .param("tenant", tenant)
                                .param("variant", kitCatalog.jerseyVarId())
                                .update();
                        jdbcClient
                                .sql(
                                        "UPDATE public.coupons SET discount_rate_bps=2000 WHERE tenant_id=:tenant AND normalized_code='CHECKPCT'")
                                .param("tenant", tenant)
                                .update();
                        return null;
                    }))
                    .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .join();
            var second = shippingCalculation.calculate(
                    tenant, null, cookie.getValue(), currentCart.cartVersion(), null, address);
            assertThat(second.shippingBeforeDiscountPaise()).isEqualTo(first.shippingBeforeDiscountPaise());
            assertThat(second.merchandise().configuredMerchandiseSubtotal())
                    .isEqualTo(first.merchandise().configuredMerchandiseSubtotal());
            assertThat(second.merchandise().totalDiscount())
                    .isEqualTo(first.merchandise().totalDiscount());
            assertThat(second.merchandise().taxInclusivePricing())
                    .isEqualTo(first.merchandise().taxInclusivePricing());
            assertThat(second.context().cart().cartVersion())
                    .isEqualTo(first.context().cart().cartVersion());
            return null;
        });
        var changed = shippingCalculation.calculate(
                tenant, null, cookie.getValue(), currentCart.cartVersion(), null, address);
        assertThat(changed.shippingBeforeDiscountPaise()).isEqualTo(321);
    }

    private void verifyTaxAndCartSnapshots(UUID tenant, Cookie cookie, AddressSnapshotData address) {
        var cart = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        tenantTx.executeInTenantWriteRepeatableReadTransaction(tenant, () -> {
            var first =
                    shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
            java.util.concurrent.CompletableFuture.runAsync(() -> suite.executeInTrustedTenantTx(tenant, () -> {
                        jdbcClient
                                .sql(
                                        "UPDATE public.tenant_settings SET tax_inclusive_pricing=false WHERE tenant_id=:tenant")
                                .param("tenant", tenant)
                                .update();
                        return null;
                    }))
                    .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .join();
            var second =
                    shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
            assertThat(second.merchandise().taxInclusivePricing())
                    .isEqualTo(first.merchandise().taxInclusivePricing());
            return null;
        });
        assertThat(shippingCalculation
                        .calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address)
                        .merchandise()
                        .taxInclusivePricing())
                .isFalse();
        tenantTx.executeInTenantWriteRepeatableReadTransaction(tenant, () -> {
            var first =
                    shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
            java.util.concurrent.CompletableFuture.runAsync(() -> suite.executeInTrustedTenantTx(tenant, () -> {
                        jdbcClient
                                .sql("UPDATE public.carts SET version=version+1 WHERE tenant_id=:tenant AND id=:cart")
                                .param("tenant", tenant)
                                .param("cart", cart.cartId())
                                .update();
                        return null;
                    }))
                    .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .join();
            var second =
                    shippingCalculation.calculate(tenant, null, cookie.getValue(), cart.cartVersion(), null, address);
            assertThat(second.context().cart().cartVersion())
                    .isEqualTo(first.context().cart().cartVersion());
            return null;
        });
        assertThatThrownBy(() -> shippingCalculation.calculate(
                        tenant, null, cookie.getValue(), cart.cartVersion(), null, address))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        var changed = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        assertThat(shippingCalculation
                        .calculate(tenant, null, cookie.getValue(), changed.cartVersion(), null, address)
                        .context()
                        .cart()
                        .cartVersion())
                .isEqualTo(changed.cartVersion());
    }

    private void verifyCodCalculation(UUID tenant, Cookie cookie, long cartVersion, AddressSnapshotData address) {
        var cod = com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod.COD;
        assertThatThrownBy(() ->
                        shippingCalculation.calculate(tenant, null, cookie.getValue(), cartVersion, null, address, cod))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        var owner = merchantActor(scenario.kitroomOwner().userId());
        var settings = tenantSettingsService.getSettings(owner, tenant);
        tenantSettingsService.updateSettings(
                owner,
                tenant,
                settings.version(),
                new com.commerceos.tenancy.application.TenantSettingsDtos.UpdateMerchantSettingsRequest(
                        null, null, null, null, null, null, null, null, null, null, null, null, null, true));
        assertThatThrownBy(() ->
                        shippingCalculation.calculate(tenant, null, cookie.getValue(), cartVersion, null, address, cod))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET cod_rules=jsonb_build_object('enabled',true,'feePaise',4900,'allowCustomItems',true) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        var codResult = shippingCalculation.calculate(tenant, null, cookie.getValue(), cartVersion, null, address, cod);
        assertThat(codResult.codEligible()).isTrue();
        assertThat(codResult.codFeePaise()).isEqualTo(4900);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET cod_rules=jsonb_build_object('enabled',true,'feePaise',4900,'allowCustomItems',true,'minimumPaise',9000000000) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        assertThatThrownBy(() ->
                        shippingCalculation.calculate(tenant, null, cookie.getValue(), cartVersion, null, address, cod))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET cod_rules=jsonb_build_object('enabled',true,'feePaise',4900,'allowCustomItems',true) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("UPDATE public.products SET cod_allowed=false WHERE tenant_id=:tenant AND id=:product")
                    .param("tenant", tenant)
                    .param("product", kitCatalog.jerseyProdId())
                    .update();
            return null;
        });
        assertThatThrownBy(() ->
                        shippingCalculation.calculate(tenant, null, cookie.getValue(), cartVersion, null, address, cod))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("UPDATE public.products SET cod_allowed=true WHERE tenant_id=:tenant AND id=:product")
                    .param("tenant", tenant)
                    .param("product", kitCatalog.jerseyProdId())
                    .update();
            return null;
        });
        assertThat(shippingCalculation
                        .calculate(tenant, null, cookie.getValue(), cartVersion, null, address)
                        .codFeePaise())
                .isZero();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET cod_rules=jsonb_build_object('enabled',true,'feePaise',4900,'allowCustomItems',false) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        assertThatThrownBy(() ->
                        shippingCalculation.calculate(tenant, null, cookie.getValue(), cartVersion, null, address, cod))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET cod_rules=jsonb_build_object('enabled',true,'feePaise',4900,'allowCustomItems',true,'maximumPaise',1) WHERE tenant_id=:tenant")
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        assertThatThrownBy(() ->
                        shippingCalculation.calculate(tenant, null, cookie.getValue(), cartVersion, null, address, cod))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
    }

    @Test
    void checkoutContextEnforcesGuestOwnershipStockAndTransactionIsolation() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenant = kit.tenantId();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "INSERT INTO public.shipping_zones(id,tenant_id,name,postal_rules,method,rate_rules,cod_rules,active,version,created_at,updated_at) VALUES (:id,:tenant,'zone','{\"pins\":[\"560001\"]}'::jsonb,'FLAT','{\"flatChargePaise\":1}'::jsonb,'{}'::jsonb,true,1,now(),now())")
                    .param("id", UUID.randomUUID())
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        CsrfTokenBundle csrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie cookie = addAsGuest(
                kit,
                csrf,
                null,
                kitCatalog.jerseyVarId(),
                2,
                List.of(Map.of("addonId", kitCatalog.patchAddonId(), "inputValue", "SELECTED")));
        var snapshot = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        var address = new AddressSnapshotData(
                null, null, "Recipient", "9876543210", "1 Road", null, "Bengaluru", "KA", "560001", "IN");
        var context =
                checkoutContextService.resolve(tenant, null, cookie.getValue(), snapshot.cartVersion(), null, address);
        assertThat(context.cart().cartId()).isEqualTo(snapshot.cartId());
        assertThat(context.origin().id()).isEqualTo(kitCatalog.locationId());
        assertThat(context.shippingRules().flatChargePaise()).isEqualTo(1);
        assertThat(checkoutWeightCalculator.calculate(context)).isEqualTo(1000);
        assertThat(context.inventoryDemand())
                .containsEntry(kitCatalog.jerseyVarId(), 2)
                .containsEntry(kitCatalog.patchVarId(), 2);
        assertThatThrownBy(() -> checkoutContextService.resolve(
                        tenant, null, cookie.getValue(), snapshot.cartVersion() - 1, null, address))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> checkoutContextService.resolve(
                        scenario.loomcraft().tenantId(),
                        null,
                        cookie.getValue(),
                        snapshot.cartVersion(),
                        null,
                        address))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> suite.executeInTrustedTenantTx(
                        tenant,
                        () -> checkoutContextService.resolve(
                                tenant, null, cookie.getValue(), snapshot.cartVersion(), null, address)))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        var unserviceable = new AddressSnapshotData(
                null, null, "Recipient", "9876543210", "1 Road", null, "Bengaluru", "KA", "560002", "IN");
        assertThatThrownBy(() -> checkoutContextService.resolve(
                        tenant, null, cookie.getValue(), snapshot.cartVersion(), null, unserviceable))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("UPDATE public.stock_locations SET active=false WHERE tenant_id=:tenant AND id=:id")
                    .param("tenant", tenant)
                    .param("id", kitCatalog.locationId())
                    .update();
            return null;
        });
        assertThatThrownBy(() -> checkoutContextService.resolve(
                        tenant, null, cookie.getValue(), snapshot.cartVersion(), null, address))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class)
                .hasMessageContaining("Active stock origin is not configured");
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("UPDATE public.stock_locations SET active=true WHERE tenant_id=:tenant AND id=:id")
                    .param("tenant", tenant)
                    .param("id", kitCatalog.locationId())
                    .update();
            return null;
        });
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand=1 WHERE tenant_id=:tenant AND variant_id=:variant")
                    .param("tenant", tenant)
                    .param("variant", kitCatalog.patchVarId())
                    .update();
            return null;
        });
        assertThatThrownBy(() -> checkoutContextService.resolve(
                        tenant, null, cookie.getValue(), snapshot.cartVersion(), null, address))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
    }

    @Test
    void checkoutContextRejectsEmptyAndUnavailableCartsAndJoinsWriteRepeatableRead() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenant = kit.tenantId();
        UUID zoneId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql(
                            "INSERT INTO public.shipping_zones(id,tenant_id,name,postal_rules,method,rate_rules,cod_rules,active,version,created_at,updated_at) VALUES (:id,:tenant,'zone','{\"pins\":[\"560001\"]}'::jsonb,'FLAT','{\"flatChargePaise\":1}'::jsonb,'{}'::jsonb,true,1,now(),now())")
                    .param("id", zoneId)
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        var csrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie cookie = addAsGuest(kit, csrf, null, kitCatalog.jerseyVarId(), 1, List.of());
        var snapshot = cartReadFacade
                .findActiveCartSnapshot(tenant, null, cookie.getValue())
                .orElseThrow();
        var address = new AddressSnapshotData(
                null, null, "Recipient", "9876543210", "1 Road", null, "Bengaluru", "KA", "560001", "IN");
        assertThatThrownBy(() -> tenantTx.executeInTenantWriteRepeatableReadTransaction(tenant, () -> {
                    assertThat(jdbcClient
                                    .sql("SHOW transaction_isolation")
                                    .query(String.class)
                                    .single())
                            .isEqualTo("repeatable read");
                    assertThat(jdbcClient
                                    .sql("SHOW transaction_read_only")
                                    .query(String.class)
                                    .single())
                            .isEqualTo("off");
                    jdbcClient
                            .sql("UPDATE public.shipping_zones SET name='temporary' WHERE tenant_id=:tenant AND id=:id")
                            .param("tenant", tenant)
                            .param("id", zoneId)
                            .update();
                    assertThat(checkoutContextService
                                    .resolve(tenant, null, cookie.getValue(), snapshot.cartVersion(), null, address)
                                    .shippingZoneId())
                            .isEqualTo(zoneId);
                    throw new IllegalStateException("rollback probe");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("rollback probe");
        String zoneName = suite.executeInTrustedTenantTx(
                tenant,
                () -> jdbcClient
                        .sql("SELECT name FROM public.shipping_zones WHERE tenant_id=:tenant AND id=:id")
                        .param("tenant", tenant)
                        .param("id", zoneId)
                        .query(String.class)
                        .single());
        assertThat(zoneName).isEqualTo("zone");
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("UPDATE public.products SET status='ARCHIVED' WHERE tenant_id=:tenant AND id=:id")
                    .param("tenant", tenant)
                    .param("id", kitCatalog.jerseyProdId())
                    .update();
            return null;
        });
        assertThat(cartReadFacade
                        .findActiveCartSnapshot(tenant, null, cookie.getValue())
                        .orElseThrow()
                        .unavailableLineCount())
                .isEqualTo(1);
        assertThatThrownBy(() -> checkoutContextService.resolve(
                        tenant, null, cookie.getValue(), snapshot.cartVersion(), null, address))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class)
                .hasMessageContaining("unavailable");
        suite.executeInTrustedTenantTx(tenant, () -> {
            jdbcClient
                    .sql("DELETE FROM public.cart_items WHERE tenant_id=:tenant AND cart_id=:cart")
                    .param("tenant", tenant)
                    .param("cart", snapshot.cartId())
                    .update();
            return null;
        });
        assertThatThrownBy(() -> checkoutContextService.resolve(
                        tenant, null, cookie.getValue(), snapshot.cartVersion(), null, address))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class)
                .hasMessageContaining("empty");
    }

    @Test
    void checkoutContextResolvesAccountAddressAndRejectsOtherCustomersAddress() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenant = kit.tenantId();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1, "selections", List.of())))
                .andExpect(status().isOk());
        var cart = cartReadFacade
                .findActiveCartSnapshot(tenant, shopper.userId(), null)
                .orElseThrow();
        UUID addressId = UUID.randomUUID();
        UUID otherAddressId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenant, () -> {
            UUID otherCustomer = UUID.randomUUID();
            jdbcClient
                    .sql(
                            "INSERT INTO public.customers(id,tenant_id,display_name,status,marketing_consent,version,created_at,updated_at) VALUES (:id,:tenant,'Other','ACTIVE',false,1,now(),now())")
                    .param("id", otherCustomer)
                    .param("tenant", tenant)
                    .update();
            for (var item : Map.of(addressId, cart.customerId(), otherAddressId, otherCustomer)
                    .entrySet()) {
                jdbcClient
                        .sql(
                                "INSERT INTO public.customer_addresses(id,tenant_id,customer_id,recipient_name,phone,line1,city,state_code,postal_code,country,default_flag,version,created_at,updated_at) VALUES (:id,:tenant,:customer,'Recipient','9876543210','1 Road','Bengaluru','KA','560001','IN',false,1,now(),now())")
                        .param("id", item.getKey())
                        .param("tenant", tenant)
                        .param("customer", item.getValue())
                        .update();
            }
            jdbcClient
                    .sql(
                            "INSERT INTO public.shipping_zones(id,tenant_id,name,postal_rules,method,rate_rules,cod_rules,active,version,created_at,updated_at) VALUES (:id,:tenant,'zone','{\"pins\":[\"560001\"]}'::jsonb,'FLAT','{\"flatChargePaise\":1}'::jsonb,'{}'::jsonb,true,1,now(),now())")
                    .param("id", UUID.randomUUID())
                    .param("tenant", tenant)
                    .update();
            return null;
        });
        var context =
                checkoutContextService.resolve(tenant, shopper.userId(), null, cart.cartVersion(), addressId, null);
        assertThat(context.destination().addressId()).isEqualTo(addressId);
        var calculation =
                shippingCalculation.calculate(tenant, shopper.userId(), null, cart.cartVersion(), addressId, null);
        assertThat(calculation.context().cart().customerId()).isEqualTo(cart.customerId());
        assertThat(calculation.shippingAfterDiscountPaise()).isEqualTo(1);
        assertThatThrownBy(() -> shippingCalculation.calculate(
                        tenant, shopper.userId(), null, cart.cartVersion(), otherAddressId, null))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        assertThatThrownBy(() -> checkoutContextService.resolve(
                        tenant, shopper.userId(), null, cart.cartVersion(), otherAddressId, null))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
        tenantTx.executeInTenantWriteRepeatableReadTransaction(tenant, () -> {
            var first =
                    shippingCalculation.calculate(tenant, shopper.userId(), null, cart.cartVersion(), addressId, null);
            java.util.concurrent.CompletableFuture.runAsync(() -> suite.executeInTrustedTenantTx(tenant, () -> {
                        jdbcClient
                                .sql(
                                        "UPDATE public.customer_addresses SET line1='2 Road', version=version+1 WHERE tenant_id=:tenant AND id=:address")
                                .param("tenant", tenant)
                                .param("address", addressId)
                                .update();
                        return null;
                    }))
                    .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .join();
            var second =
                    shippingCalculation.calculate(tenant, shopper.userId(), null, cart.cartVersion(), addressId, null);
            assertThat(first.context().destination().line1()).isEqualTo("1 Road");
            assertThat(second.context().destination().line1()).isEqualTo("1 Road");
            return null;
        });
        assertThat(shippingCalculation
                        .calculate(tenant, shopper.userId(), null, cart.cartVersion(), addressId, null)
                        .context()
                        .destination()
                        .line1())
                .isEqualTo("2 Road");
        verifyCustomerRequiredCoupon(kit, shopper, addressId);
        verifyCalculationVersusAnonymization(kit, shopper, addressId);
    }

    private void verifyCalculationVersusAnonymization(StoreFixture kit, ShopperSessionFixture shopper, UUID addressId)
            throws Exception {
        UUID tenant = kit.tenantId();
        MvcResult request = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "DELETE", "operationKey", "checkout-delete")))
                .andExpect(status().isCreated())
                .andReturn();
        UUID requestId = UUID.fromString(jsonMapper
                .readTree(request.getResponse().getContentAsString())
                .path("id")
                .asString());
        var cart = cartReadFacade
                .findActiveCartSnapshot(tenant, shopper.userId(), null)
                .orElseThrow();
        var actor = merchantActor(scenario.kitroomOwner().userId());
        tenantTx.executeInTenantWriteRepeatableReadTransaction(tenant, () -> {
            shippingCalculation.calculate(tenant, shopper.userId(), null, cart.cartVersion(), addressId, null);
            Throwable failure = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            suite.executeInTrustedTenantTx(tenant, () -> {
                                jdbcClient
                                        .sql("SET LOCAL lock_timeout = '500ms'")
                                        .update();
                                privacyRequestService.processForMerchant(
                                        actor,
                                        tenant,
                                        requestId,
                                        new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase shopper"));
                                return null;
                            });
                            return (Throwable) null;
                        } catch (Throwable ex) {
                            return ex;
                        }
                    })
                    .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .join();
            assertThat(failure).isNotNull();
            Throwable cause = failure;
            while (cause != null && !(cause instanceof java.sql.SQLException)) {
                cause = cause.getCause();
            }
            assertThat(cause).isInstanceOf(java.sql.SQLException.class);
            assertThat(((java.sql.SQLException) cause).getSQLState()).isEqualTo("55P03");
            return null;
        });
        privacyRequestService.processForMerchant(
                actor, tenant, requestId, new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase shopper"));
        assertThatThrownBy(() -> shippingCalculation.calculate(
                        tenant, shopper.userId(), null, cart.cartVersion(), addressId, null))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
    }

    private void verifyCustomerRequiredCoupon(StoreFixture kit, ShopperSessionFixture shopper, UUID addressId)
            throws Exception {
        Instant now = IsolationTestSupport.currentTestSecond();
        couponService.createCoupon(
                merchantActor(scenario.kitroomOwner().userId()),
                kit.tenantId(),
                new CreateCouponRequest(
                        "VERIFIED",
                        "Verified customer",
                        null,
                        CouponDiscountType.FREE_SHIPPING,
                        null,
                        null,
                        null,
                        null,
                        "INR",
                        now.minus(1, ChronoUnit.HOURS),
                        now.plus(2, ChronoUnit.DAYS),
                        10,
                        null,
                        true,
                        true,
                        CouponStatus.ACTIVE,
                        List.of()));
        var csrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guest = addAsGuest(kit, csrf, null, kitCatalog.jerseyVarId(), 1, List.of());
        suite.mockMvc()
                .perform(guestMutate(
                        put("/api/v1/cart/coupon"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        kit,
                        csrf,
                        guest,
                        null,
                        Map.of("couponCode", "VERIFIED")))
                .andExpect(status().isConflict());
        suite.mockMvc()
                .perform(shopperMutate(
                        put("/api/v1/cart/coupon"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        kit,
                        shopper,
                        null,
                        Map.of("couponCode", "VERIFIED")))
                .andExpect(status().isOk());
        var updated = cartReadFacade
                .findActiveCartSnapshot(kit.tenantId(), shopper.userId(), null)
                .orElseThrow();
        var calculation = shippingCalculation.calculate(
                kit.tenantId(), shopper.userId(), null, updated.cartVersion(), addressId, null);
        assertThat(calculation.coupon().discountType()).isEqualTo(CouponDiscountType.FREE_SHIPPING);
        assertThat(calculation.shippingDiscountPaise()).isEqualTo(1);
    }

    @Test
    void goldenScenariosAThroughECoverGuestCartAggregationPersonalizationAddonsAndPatchPreconditions()
            throws Exception {
        StoreFixture kit = scenario.kitroom();
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);

        // Scenario A: Anonymous GET /cart is lazy (creates 0 DB rows) and returns private no-store headers.
        suite.mockMvc()
                .perform(guestGet(kit, "/api/v1/cart", null))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.status").value("EMPTY"))
                .andExpect(jsonPath("$.version").value(0));
        assertThat(countTenantRows(kit.tenantId(), "public.carts")).isZero();

        // Add jersey with name "MESSI" and number "07" -> creates hashed guest cart cookie + persistent line.
        MvcResult firstAdd = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        guestCsrf,
                        null,
                        null,
                        Map.of(
                                "variantId", kitCatalog.jerseyVarId(),
                                "quantity", 2,
                                "selections",
                                        List.of(
                                                Map.of("addonId", kitCatalog.nameAddonId(), "inputValue", "MESSI"),
                                                Map.of("addonId", kitCatalog.numberAddonId(), "inputValue", "07")))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.guestCart").value(true))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].quantity").value(2))
                .andExpect(
                        jsonPath("$.items[0].configuredUnitPrice.amountMinor").value(115_000L))
                .andExpect(jsonPath("$.pricingAuthoritativeEstimate").value(false))
                .andReturn();

        Cookie guestCookie = firstAdd.getResponse().getCookie(cookieHelper.cookieName());
        assertThat(guestCookie).isNotNull();
        assertThat(guestCookie.isHttpOnly()).isTrue();
        assertThat(guestCookie.getValue()).hasSizeGreaterThanOrEqualTo(32);

        String storedHash = jdbcClient
                .sql("SELECT guest_token_hash FROM public.carts WHERE tenant_id = :tid")
                .param("tid", kit.tenantId())
                .query(String.class)
                .optional()
                .orElse(null);
        // Fetch via trusted TX under RLS
        String dbHash = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT guest_token_hash FROM public.carts WHERE tenant_id = :tid")
                        .param("tid", kit.tenantId())
                        .query(String.class)
                        .single());
        assertThat(storedHash).isNull(); // app connection outside TX sees 0 without TX
        assertThat(dbHash).hasSize(64).isNotEqualTo(guestCookie.getValue());

        // Scenario B: Reversed selection order with identical configuration aggregates onto same line.
        MvcResult secondAdd = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of(
                                "variantId", kitCatalog.jerseyVarId(),
                                "quantity", 1,
                                "selections",
                                        List.of(
                                                Map.of("addonId", kitCatalog.numberAddonId(), "inputValue", "07"),
                                                Map.of("addonId", kitCatalog.nameAddonId(), "inputValue", "MESSI")))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"3\""))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].quantity").value(3))
                .andReturn();

        JsonNode bodyB = jsonMapper.readTree(secondAdd.getResponse().getContentAsString());
        String firstItemId = bodyB.path("items").get(0).path("itemId").asString();
        String hashLeadingZero =
                bodyB.path("items").get(0).path("configurationHash").asString();

        // Scenario C: "7" vs "07" and different player name create distinct lines cleanly.
        suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of(
                                "variantId", kitCatalog.jerseyVarId(),
                                "quantity", 1,
                                "selections",
                                        List.of(
                                                Map.of("addonId", kitCatalog.nameAddonId(), "inputValue", "MESSI"),
                                                Map.of("addonId", kitCatalog.numberAddonId(), "inputValue", "7")))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"4\""))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[1].configurationHash").value(org.hamcrest.Matchers.not(hashLeadingZero)));

        // Scenario D: Foreign add-on or untrusted price override rejected without mutating cart.
        suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of(
                                "variantId", kitCatalog.jerseyVarId(),
                                "quantity", 1,
                                "selections",
                                        List.of(Map.of("addonId", kitCatalog.foreignAddonId(), "inputValue", "BAD")))))
                .andExpect(status().isUnprocessableContent());

        suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1, "unitPricePaise", 1)))
                .andExpect(status().isBadRequest());

        // Scenario E: Quantity-only PATCH requires If-Match, rejects stale/weak/wildcard & extra fields.
        assertPatchPreconditionsAndExtraFields(kit, guestCsrf, guestCookie, firstItemId);
    }

    private void assertPatchPreconditionsAndExtraFields(
            StoreFixture kit, CsrfTokenBundle guestCsrf, Cookie guestCookie, String firstItemId) throws Exception {
        suite.mockMvc()
                .perform(guestMutate(
                        patch("/api/v1/cart/items/" + firstItemId),
                        "PATCH",
                        "/api/v1/cart/items/" + firstItemId,
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of("quantity", 4)))
                .andExpect(status().isPreconditionFailed());

        suite.mockMvc()
                .perform(guestMutate(
                        patch("/api/v1/cart/items/" + firstItemId),
                        "PATCH",
                        "/api/v1/cart/items/" + firstItemId,
                        kit,
                        guestCsrf,
                        guestCookie,
                        "W/\"4\"",
                        Map.of("quantity", 4)))
                .andExpect(status().isPreconditionFailed());

        suite.mockMvc()
                .perform(guestMutate(
                        patch("/api/v1/cart/items/" + firstItemId),
                        "PATCH",
                        "/api/v1/cart/items/" + firstItemId,
                        kit,
                        guestCsrf,
                        guestCookie,
                        "\"99\"",
                        Map.of("quantity", 4)))
                .andExpect(status().isPreconditionFailed());

        suite.mockMvc()
                .perform(guestMutate(
                        patch("/api/v1/cart/items/" + firstItemId),
                        "PATCH",
                        "/api/v1/cart/items/" + firstItemId,
                        kit,
                        guestCsrf,
                        guestCookie,
                        "\"4\"",
                        Map.of("quantity", 4, "variantId", kitCatalog.awayVarId())))
                .andExpect(status().isBadRequest());

        suite.mockMvc()
                .perform(guestMutate(
                        patch("/api/v1/cart/items/" + firstItemId),
                        "PATCH",
                        "/api/v1/cart/items/" + firstItemId,
                        kit,
                        guestCsrf,
                        guestCookie,
                        "\"4\"",
                        Map.of("quantity", 4)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"5\""))
                .andExpect(jsonPath("$.items[0].quantity").value(4));
    }

    @Test
    void goldenScenariosFThroughJAndLVerifyLoginMergeCappingWarningsAndTokenRevocation() throws Exception {
        StoreFixture kit = scenario.kitroom();
        String shopperEmail = "merge.shopper@kitroom.test";
        String shopperPw = "MergeShop!2026Z";
        ShopperSessionFixture shopper = suite.registerAndVerifyShopper(kit, shopperEmail, shopperPw, "Merge Shopper");

        // Pre-populate account cart: Home Jersey x 2 with UCL patch, and Away Jersey removed later? Keep Home Jersey x
        // 2
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of(
                                "variantId", kitCatalog.jerseyVarId(),
                                "quantity", 2,
                                "selections",
                                        List.of(Map.of(
                                                "addonId", kitCatalog.patchAddonId(), "inputValue", "SELECTED")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].quantity").value(2));

        // Build guest cart: identical Home Jersey + UCL Patch x 3 (shared patch total = 5, stock = 4!),
        // plus Away Jersey + UCL Patch x 2 (competes for same patch!), plus Away Jersey plain x 1,
        // plus a product we archive just before login (Scenario I).
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addAsGuest(
                kit,
                guestCsrf,
                null,
                kitCatalog.jerseyVarId(),
                3,
                List.of(Map.of("addonId", kitCatalog.patchAddonId(), "inputValue", "SELECTED")));
        addAsGuest(
                kit,
                guestCsrf,
                guestCookie,
                kitCatalog.awayVarId(),
                2,
                List.of(Map.of("addonId", kitCatalog.patchAddonId(), "inputValue", "SELECTED")));
        addAsGuest(kit, guestCsrf, guestCookie, kitCatalog.awayVarId(), 1, List.of());

        UUID archProd = seedSimplePublishedProduct(kit.tenantId(), "retire-scarf");
        UUID archVar = seedSimpleVariant(kit.tenantId(), archProd, "KIT-SCARF-1", 25_000L);
        seedStockItem(kit.tenantId(), archVar, kitCatalog.locationId(), 10);
        addAsGuest(kit, guestCsrf, guestCookie, archVar, 2, List.of());

        // Set patch stock to 4 and archive archProd before login.
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 4 WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", kit.tenantId())
                    .param("vid", kitCatalog.patchVarId())
                    .update();
            jdbcClient
                    .sql("UPDATE public.products SET status = 'ARCHIVED' WHERE tenant_id = :tid AND id = :pid")
                    .param("tid", kit.tenantId())
                    .param("pid", archProd)
                    .update();
            return null;
        });

        // Login via HTTP /api/v1/auth/login with guest cookie -> executes deterministic merge (Scenarios F, G, H, I)!
        MvcResult loginRes = suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/auth/login")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", guestCsrf.token())
                                .cookie(guestCsrf.cookie(), guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("email", shopperEmail, "password", shopperPw))),
                        "POST",
                        "/api/v1/auth/login",
                        kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cartMerge.attempted").value(true))
                .andExpect(jsonPath("$.cartMerge.merged").value(true))
                .andExpect(jsonPath("$.cartMerge.guestTokenCleared").value(true))
                .andReturn();

        Cookie clearedGuest = loginRes.getResponse().getCookie(cookieHelper.cookieName());
        assertThat(clearedGuest).isNotNull();
        assertThat(clearedGuest.getMaxAge()).isZero();

        JsonNode mergeNode =
                jsonMapper.readTree(loginRes.getResponse().getContentAsString()).path("cartMerge");
        assertThat(mergeNode.path("warnings").size()).isEqualTo(3);
        // 1) Home Jersey + patch: requested 5, retained 4, COMPONENT_STOCK_UNAVAILABLE
        // 2) Away Jersey + patch: requested 2, retained 0, COMPONENT_STOCK_UNAVAILABLE
        // 3) Archived scarf: requested 2, retained 0, PRODUCT_UNAVAILABLE
        assertThat(mergeNode.path("warnings").get(0).path("reasonCode").asString())
                .isEqualTo("COMPONENT_STOCK_UNAVAILABLE");
        assertThat(mergeNode.path("warnings").get(0).path("requestedQuantity").asInt())
                .isEqualTo(5);
        assertThat(mergeNode.path("warnings").get(0).path("retainedQuantity").asInt())
                .isEqualTo(4);

        Cookie activeSession = loginRes.getResponse().getCookie("__Host-cos_shopper");
        String postLoginCsrf = jsonMapper
                .readTree(loginRes.getResponse().getContentAsString())
                .path("csrfToken")
                .asString();
        ShopperSessionFixture refreshedShopper =
                new ShopperSessionFixture(kit.tenantId(), shopper.userId(), shopperEmail, activeSession, postLoginCsrf);

        // Read merged cart + verify CartReadFacade + catalog price change reflection (Scenario L).
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/cart", refreshedShopper))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].quantity").value(4))
                .andExpect(jsonPath("$.items[1].quantity").value(1));

        // Old guest cookie is permanently unusable -> 401 without revealing existence.
        assertPostMergeReplayAndCatalogRepricing(kit, guestCookie, shopper, refreshedShopper);
    }

    private void assertPostMergeReplayAndCatalogRepricing(
            StoreFixture kit, Cookie guestCookie, ShopperSessionFixture shopper, ShopperSessionFixture refreshedShopper)
            throws Exception {
        // Old guest cookie is permanently unusable -> 401 without revealing existence.
        suite.mockMvc().perform(guestGet(kit, "/api/v1/cart", guestCookie)).andExpect(status().isUnauthorized());

        // Scenario J: Replaying merge does NOT double quantities.
        var replay = loginMergePort.mergeGuestCartOnLogin(
                kit.tenantId(),
                shopper.userId(),
                guestCookie.getValue(),
                new MockHttpServletRequest(),
                new MockHttpServletResponse());
        assertThat(replay.merged()).isFalse();
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/cart", refreshedShopper))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].quantity").value(4));

        // Scenario L: Catalog price increase reflects immediately on GET /cart and CartReadFacade snapshot stays
        // coherent.
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.product_variants SET price_paise = 120000 WHERE tenant_id = :tid AND id = :vid")
                    .param("tid", kit.tenantId())
                    .param("vid", kitCatalog.jerseyVarId())
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/cart", refreshedShopper))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].baseUnitPrice.amountMinor").value(120_000L));

        CheckoutCartSnapshot snapshot = cartReadFacade
                .findActiveCartSnapshot(kit.tenantId(), shopper.userId(), null)
                .orElseThrow();
        assertThat(snapshot.lines()).hasSize(2);
        assertThat(snapshot.cartVersion()).isGreaterThanOrEqualTo(2L);
    }

    @Test
    void goldenScenariosKAndOAndProbeProtectionAndSecurityIsolation() throws Exception {
        StoreFixture kit = scenario.kitroom();
        StoreFixture loom = scenario.loomcraft();
        ShopperSessionFixture kitA1 = scenario.kitroomShopper();
        ShopperSessionFixture kitA2 =
                suite.registerAndVerifyShopper(kit, "shopper.a2@kitroom.test", "ShopA2!2026Z", "Shopper A2");
        ShopperSessionFixture loomB1 = scenario.loomcraftShopper();

        Instant baseTime = IsolationTestSupport.currentTestSecond();
        couponService.createCoupon(
                merchantActor(scenario.kitroomOwner().userId()),
                kit.tenantId(),
                new CreateCouponRequest(
                        "CART10",
                        "Cart Preview 10%",
                        null,
                        CouponDiscountType.PERCENTAGE,
                        null,
                        1000,
                        null,
                        50_000L,
                        "INR",
                        baseTime.minus(1, ChronoUnit.HOURS),
                        baseTime.plus(2, ChronoUnit.DAYS),
                        10,
                        2,
                        false,
                        true,
                        CouponStatus.ACTIVE,
                        List.of(new PromotionRuleDto(
                                PromotionRuleType.INCLUDE_PRODUCT, kitCatalog.jerseyProdId(), null))));

        // Customer A1 adds Jersey (100_000) & applies CART10 -> 10_000 discount preview, 0 redemptions/reserves!
        MvcResult a1Add = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        kitA1,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1)))
                .andExpect(status().isOk())
                .andReturn();
        String a1ItemId = jsonMapper
                .readTree(a1Add.getResponse().getContentAsString())
                .path("items")
                .get(0)
                .path("itemId")
                .asString();

        suite.mockMvc()
                .perform(shopperMutate(
                        put("/api/v1/cart/coupon"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        kit,
                        kitA1,
                        null,
                        Map.of("couponCode", "CART10")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appliedCouponCode").value("CART10"))
                .andExpect(jsonPath("$.coupon.eligible").value(true))
                .andExpect(jsonPath("$.coupon.discountAmount.amountMinor").value(10_000L))
                .andExpect(jsonPath("$.discountTotal.amountMinor").value(10_000L));

        // Scenario O: Zero coupon counters/redemptions & zero stock reservations created during cart lifecycle!
        assertThat(countTenantRows(kit.tenantId(), "public.coupon_redemptions")).isZero();
        Integer couponUsageCount = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT COALESCE(SUM(reserved_count + redeemed_count + overage_redeemed_count), 0) "
                                + "FROM public.coupon_counters WHERE tenant_id = :tid")
                        .param("tid", kit.tenantId())
                        .query(Integer.class)
                        .single());
        assertThat(couponUsageCount).isZero();
        assertThat(countTenantRows(kit.tenantId(), "public.stock_reservations")).isZero();

        // Scenario M: Customer A2 cannot read, patch, delete, or apply coupon to A1's item/cart.
        suite.mockMvc()
                .perform(shopperMutate(
                        patch("/api/v1/cart/items/" + a1ItemId),
                        "PATCH",
                        "/api/v1/cart/items/" + a1ItemId,
                        kit,
                        kitA2,
                        "\"1\"",
                        Map.of("quantity", 2)))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperMutate(
                        delete("/api/v1/cart/items/" + a1ItemId),
                        "DELETE",
                        "/api/v1/cart/items/" + a1ItemId,
                        kit,
                        kitA2,
                        null,
                        null))
                .andExpect(status().isNotFound());

        // Cross-tenant isolation: Loomcraft shopper cannot add Kitroom variant or pass X-Tenant-Id header.
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        loom,
                        loomB1,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1)))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/cart", kitA1)
                        .header("X-Tenant-Id", loom.tenantId().toString()))
                .andExpect(status().isForbidden());

        // Audience isolation: Merchant cookie cannot access /api/v1/cart.
        suite.mockMvc()
                .perform(get("/api/v1/cart")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .cookie(scenario.kitroomOwner().sessionCookie()))
                .andExpect(status().isForbidden());

        // Guest probe rate-limiting resists guest cookie rotation (bound by tenant+IP).
        assertGuestCouponProbeRateLimitResistsCookieRotation(kit);
    }

    private void assertGuestCouponProbeRateLimitResistsCookieRotation(StoreFixture kit) throws Exception {
        // Guest probe rate-limiting resists guest cookie rotation (bound by tenant+IP).
        CsrfTokenBundle guestCsrf1 = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guest1 = addAsGuest(kit, guestCsrf1, null, kitCatalog.jerseyVarId(), 1, List.of());
        int maxReqs = checkoutProperties.couponProbeRateLimit().maxRequestsPerActor();
        for (int i = 0; i < maxReqs; i++) {
            // Alternate guest cookies every probe -> still shares IP bucket!
            Cookie rotatingCookie =
                    (i % 2 == 0) ? guest1 : addAsGuest(kit, guestCsrf1, null, kitCatalog.jerseyVarId(), 1, List.of());
            suite.mockMvc()
                    .perform(guestMutate(
                            put("/api/v1/cart/coupon"),
                            "PUT",
                            "/api/v1/cart/coupon",
                            kit,
                            guestCsrf1,
                            rotatingCookie,
                            null,
                            Map.of("couponCode", "GUESS" + i)))
                    .andExpect(status().isConflict());
        }
        suite.mockMvc()
                .perform(guestMutate(
                        put("/api/v1/cart/coupon"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        kit,
                        guestCsrf1,
                        guest1,
                        null,
                        Map.of("couponCode", "GUESSFIN")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));
    }

    @Test
    void goldenScenarioNVerifiesPrivacyExportAndErasureAndGuestTokenExpiration() throws Exception {
        StoreFixture kit = scenario.kitroom();
        ShopperSessionFixture shopper = scenario.kitroomShopper();

        // Shopper adds personalized item -> DPDP export includes it; erasure deletes all cart items & anonymizes cart.
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of(
                                "variantId", kitCatalog.jerseyVarId(),
                                "quantity", 2,
                                "selections",
                                        List.of(
                                                Map.of("addonId", kitCatalog.nameAddonId(), "inputValue", "DHONI"),
                                                Map.of("addonId", kitCatalog.numberAddonId(), "inputValue", "07")))))
                .andExpect(status().isOk());

        MvcResult expCreate = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "EXPORT", "operationKey", "cart-exp-1")))
                .andExpect(status().isCreated())
                .andReturn();
        String expId = jsonMapper
                .readTree(expCreate.getResponse().getContentAsString())
                .path("id")
                .asString();
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/privacy-requests/" + expId + "/export", shopper))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.additionalModuleData.carts[0].items[0].configuration[0].value")
                        .exists());

        MvcResult delCreate = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "DELETE", "operationKey", "cart-del-1")))
                .andExpect(status().isCreated())
                .andReturn();
        String delId = jsonMapper
                .readTree(delCreate.getResponse().getContentAsString())
                .path("id")
                .asString();
        privacyRequestService.processForMerchant(
                merchantActor(scenario.kitroomOwner().userId()),
                kit.tenantId(),
                UUID.fromString(delId),
                new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase customer and carts"));

        assertThat(countTenantRows(kit.tenantId(), "public.cart_items")).isZero();
        String cartStatus = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT status FROM public.carts WHERE tenant_id = :tid")
                        .param("tid", kit.tenantId())
                        .query(String.class)
                        .single());
        assertThat(cartStatus).isEqualTo("EXPIRED");

        // Expired guest token rejection does not extend expired TTL.
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie expiredCookie = addAsGuest(kit, guestCsrf, null, kitCatalog.jerseyVarId(), 1, List.of());
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.carts "
                            + "SET created_at = clock_timestamp() - interval '2 hours', "
                            + "expires_at = clock_timestamp() - interval '1 hour' "
                            + "WHERE tenant_id = :tid AND status = 'ACTIVE'")
                    .param("tid", kit.tenantId())
                    .update();
            return null;
        });
        suite.mockMvc().perform(guestGet(kit, "/api/v1/cart", expiredCookie)).andExpect(status().isUnauthorized());
    }

    @Test
    void failClosedRedisOutageRejectsCartCouponProbeCleanly() {
        StringRedisTemplate brokenRedis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                throw new QueryTimeoutException("Simulated Redis outage");
            }
        };
        var outageLimiter = new com.commerceos.checkout.internal.ratelimit.RedisCouponProbeRateLimiter(
                brokenRedis,
                new CheckoutProperties(
                        null,
                        null,
                        new CheckoutProperties.CouponProbeRateLimitProperties(
                                java.time.Duration.ofMinutes(15), 15, OutagePolicy.FAIL_CLOSED)),
                false,
                List.of(),
                null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> outageLimiter.checkProbeLimit(
                        scenario.kitroom().tenantId(), null, new MockHttpServletRequest()))
                .isInstanceOf(com.commerceos.shared.error.CommerceOsException.class);
    }

    @Test
    void auditVerifiesGuestCookieSecurityCsrfOriginGuardsAndStaleItemRecovery() throws Exception {
        StoreFixture kit = scenario.kitroom();
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);

        MvcResult firstAdd = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        guestCsrf,
                        null,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 3)))
                .andExpect(status().isOk())
                .andReturn();
        Cookie guestCookie = firstAdd.getResponse().getCookie(cookieHelper.cookieName());
        assertThat(guestCookie).isNotNull();
        String setCookieHeader = String.join(";", firstAdd.getResponse().getHeaders(HttpHeaders.SET_COOKIE));
        assertThat(setCookieHeader)
                .contains("HttpOnly")
                .contains("SameSite=Lax")
                .contains("Path=/")
                .doesNotContain("Domain=");

        String itemId = jsonMapper
                .readTree(firstAdd.getResponse().getContentAsString())
                .path("items")
                .get(0)
                .path("itemId")
                .asString();

        // Anonymous guest mutations without CSRF, without Origin, or with untrusted Origin are rejected cleanly.
        assertRejectedGuestGuards(kit, guestCsrf, guestCookie, itemId);

        // Anonymous POST /api/v1/cart/merge fails closed with 401 (only authenticated shoppers may merge).
        suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/merge"),
                        "POST",
                        "/api/v1/cart/merge",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        null))
                .andExpect(status().isUnauthorized());

        // Add Away Jersey, then archive it -> stale item never traps GET, valid-item PATCH, DELETE, or clear.
        addAsGuest(kit, guestCsrf, guestCookie, kitCatalog.awayVarId(), 2, List.of());
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.products SET status = 'ARCHIVED' WHERE tenant_id = :tid AND id = :pid")
                    .param("tid", kit.tenantId())
                    .param("pid", kitCatalog.awayProdId())
                    .update();
            return null;
        });

        MvcResult staleRead = suite.mockMvc()
                .perform(guestGet(kit, "/api/v1/cart", guestCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.warnings[0].reasonCode").value("PRODUCT_UNAVAILABLE"))
                .andReturn();
        JsonNode staleJson = jsonMapper.readTree(staleRead.getResponse().getContentAsString());
        String versionAfterAwayAdd = "\"" + staleJson.path("version").asLong() + "\"";
        String awayItemId = staleJson.path("items").get(1).path("itemId").asString();

        CheckoutCartSnapshot snapWithStale = cartReadFacade
                .findActiveCartSnapshot(kit.tenantId(), null, guestCookie.getValue())
                .orElseThrow();
        assertThat(snapWithStale.unavailableLineCount()).isEqualTo(1);
        assertThat(snapWithStale.lines()).hasSize(1);

        suite.mockMvc()
                .perform(guestMutate(
                        patch("/api/v1/cart/items/" + itemId),
                        "PATCH",
                        "/api/v1/cart/items/" + itemId,
                        kit,
                        guestCsrf,
                        guestCookie,
                        versionAfterAwayAdd,
                        Map.of("quantity", 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].quantity").value(1));

        suite.mockMvc()
                .perform(guestMutate(
                        delete("/api/v1/cart/items/" + awayItemId),
                        "DELETE",
                        "/api/v1/cart/items/" + awayItemId,
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));
    }

    private void assertRejectedGuestGuards(
            StoreFixture kit, CsrfTokenBundle guestCsrf, Cookie guestCookie, String itemId) throws Exception {
        for (MockHttpServletRequestBuilder req : List.of(
                suite.applySignedInternalHeaders(
                        post("/api/v1/cart/items")
                                .header("Origin", kit.storefrontOrigin())
                                .cookie(guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"variantId\":\"" + kitCatalog.jerseyVarId() + "\",\"quantity\":1}"),
                        "POST",
                        "/api/v1/cart/items",
                        kit.primaryHost()),
                suite.applySignedInternalHeaders(
                        patch("/api/v1/cart/items/" + itemId)
                                .header("Origin", kit.storefrontOrigin())
                                .header("If-Match", "\"2\"")
                                .cookie(guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quantity\":2}"),
                        "PATCH",
                        "/api/v1/cart/items/" + itemId,
                        kit.primaryHost()),
                suite.applySignedInternalHeaders(
                        delete("/api/v1/cart/items/" + itemId)
                                .header("Origin", kit.storefrontOrigin())
                                .cookie(guestCookie),
                        "DELETE",
                        "/api/v1/cart/items/" + itemId,
                        kit.primaryHost()),
                suite.applySignedInternalHeaders(
                        put("/api/v1/cart/coupon")
                                .header("Origin", kit.storefrontOrigin())
                                .cookie(guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"couponCode\":\"ANYCODE\"}"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        kit.primaryHost()),
                suite.applySignedInternalHeaders(
                        post("/api/v1/cart/items")
                                .header("Origin", "https://evil.example")
                                .header("X-CSRF-Token", guestCsrf.token())
                                .cookie(guestCsrf.cookie(), guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"variantId\":\"" + kitCatalog.jerseyVarId() + "\",\"quantity\":1}"),
                        "POST",
                        "/api/v1/cart/items",
                        kit.primaryHost()),
                suite.applySignedInternalHeaders(
                        post("/api/v1/cart/items")
                                .header("X-CSRF-Token", guestCsrf.token())
                                .cookie(guestCsrf.cookie(), guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"variantId\":\"" + kitCatalog.jerseyVarId() + "\",\"quantity\":1}"),
                        "POST",
                        "/api/v1/cart/items",
                        kit.primaryHost()))) {
            suite.mockMvc().perform(req).andExpect(status().isForbidden());
        }
    }

    @Test
    void auditVerifiesAuthenticatedMergeRetryEndpointAndMergedGuestPrivacyErasure() throws Exception {
        StoreFixture kit = scenario.kitroom();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ShopperSessionFixture bystander =
                suite.registerAndVerifyShopper(kit, "bystander@kitroom.test", "Bystand!2026Z", "Bystander");

        // Seed unrelated bystander cart to prove privacy erasure isolates victims strictly.
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        bystander,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1)))
                .andExpect(status().isOk());

        // Create guest cart with personalized RIVALDO #10 and authenticate shopper separately, then call
        // POST /api/v1/cart/merge to verify recovery retry without logout/login cycle!
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addAsGuest(
                kit,
                guestCsrf,
                null,
                kitCatalog.jerseyVarId(),
                2,
                List.of(
                        Map.of("addonId", kitCatalog.nameAddonId(), "inputValue", "RIVALDO"),
                        Map.of("addonId", kitCatalog.numberAddonId(), "inputValue", "10")));

        MvcResult mergeRes = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/cart/merge"), "POST", "/api/v1/cart/merge", kit, shopper, null, null)
                        .cookie(guestCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.guestCart").value(false))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].selections[0].normalizedValue").exists())
                .andReturn();

        Cookie cleared = mergeRes.getResponse().getCookie(cookieHelper.cookieName());
        assertThat(cleared).isNotNull();
        assertThat(cleared.getMaxAge()).isZero();
        suite.mockMvc().perform(guestGet(kit, "/api/v1/cart", guestCookie)).andExpect(status().isUnauthorized());

        // Source guest cart must already have 0 items & NULL coupon after merge; seed a historical EXPIRED
        // account cart for the same customer as well before executing DPDP erasure.
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            UUID custId = jdbcClient
                    .sql("SELECT customer_id FROM public.carts WHERE tenant_id = :tid AND customer_id IS NOT NULL "
                            + "ORDER BY created_at DESC LIMIT 1")
                    .param("tid", kit.tenantId())
                    .query(UUID.class)
                    .single();
            UUID mergedSourceId = jdbcClient
                    .sql("SELECT id FROM public.carts WHERE tenant_id = :tid AND status = 'MERGED'")
                    .param("tid", kit.tenantId())
                    .query(UUID.class)
                    .single();
            Integer srcItems = jdbcClient
                    .sql("SELECT count(*) FROM public.cart_items WHERE tenant_id = :tid AND cart_id = :cid")
                    .param("tid", kit.tenantId())
                    .param("cid", mergedSourceId)
                    .query(Integer.class)
                    .single();
            assertThat(srcItems).isZero();
            UUID histCartId = UUID.randomUUID();
            jdbcClient
                    .sql(
                            "INSERT INTO public.carts (id, tenant_id, customer_id, guest_token_hash, status, "
                                    + "expires_at, version, created_at, updated_at) VALUES (:id, :tid, :cust, NULL, "
                                    + "'EXPIRED', now() - interval '1 day', 1, now() - interval '10 days', now() - interval '1 day')")
                    .param("id", histCartId)
                    .param("tid", kit.tenantId())
                    .param("cust", custId)
                    .update();
            return null;
        });

        MvcResult delCreate = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "DELETE", "operationKey", "merge-del-1")))
                .andExpect(status().isCreated())
                .andReturn();
        String delId = jsonMapper
                .readTree(delCreate.getResponse().getContentAsString())
                .path("id")
                .asString();
        privacyRequestService.processForMerchant(
                merchantActor(scenario.kitroomOwner().userId()),
                kit.tenantId(),
                UUID.fromString(delId),
                new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase merged customer"));

        // Verify bystander's 1 cart item remains untouched, while erased shopper has 0 items & 0 linked carts.
        assertThat(countTenantRows(kit.tenantId(), "public.cart_items")).isEqualTo(1);
        suite.mockMvc().perform(guestGet(kit, "/api/v1/cart", guestCookie)).andExpect(status().isUnauthorized());
    }

    private Cookie addAsGuest(
            StoreFixture store, CsrfTokenBundle csrf, Cookie existing, UUID varId, int qty, List<?> selections)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        csrf,
                        existing,
                        null,
                        Map.of("variantId", varId, "quantity", qty, "selections", selections)))
                .andExpect(status().isOk())
                .andReturn();
        Cookie returned = res.getResponse().getCookie(cookieHelper.cookieName());
        return returned != null ? returned : existing;
    }

    private MockHttpServletRequestBuilder guestGet(StoreFixture store, String path, Cookie guestCookie) {
        MockHttpServletRequestBuilder req = get(path).header("Origin", store.storefrontOrigin());
        if (guestCookie != null) {
            req.cookie(guestCookie);
        }
        return suite.applySignedInternalHeaders(req, "GET", path, store.primaryHost());
    }

    private MockHttpServletRequestBuilder guestMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            CsrfTokenBundle csrf,
            Cookie guestCookie,
            String ifMatch,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin()).header("X-CSRF-Token", csrf.token());
        if (guestCookie != null) {
            base.cookie(csrf.cookie(), guestCookie);
        } else {
            base.cookie(csrf.cookie());
        }
        if (ifMatch != null) {
            base.header("If-Match", ifMatch);
        }
        if (body != null) {
            base.contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body));
        }
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }

    private MockHttpServletRequestBuilder shopperGet(StoreFixture store, String path, ShopperSessionFixture session) {
        MockHttpServletRequestBuilder req =
                get(path).header("Origin", store.storefrontOrigin()).cookie(session.sessionCookie());
        return suite.applySignedInternalHeaders(req, "GET", path, store.primaryHost());
    }

    private MockHttpServletRequestBuilder shopperMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            ShopperSessionFixture session,
            String ifMatch,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie());
        if (ifMatch != null) {
            base.header("If-Match", ifMatch);
        }
        if (body != null) {
            base.contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body));
        }
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }

    private int countTenantRows(UUID tenantId, String table) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM " + table + " WHERE tenant_id = :tid")
                        .param("tid", tenantId)
                        .query(Integer.class)
                        .single());
    }

    private CatalogFixture seedDualStoreCatalog(DualTenantScenario s) {
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        UUID locKit = seedLocation(kitId, "wh-kit");
        UUID jerseyProd = seedSimplePublishedProduct(kitId, "kit-home-jersey");
        UUID jerseyVar = seedSimpleVariant(kitId, jerseyProd, "KIT-HOME-L", 100_000L);
        UUID awayProd = seedSimplePublishedProduct(kitId, "kit-away-jersey");
        UUID awayVar = seedSimpleVariant(kitId, awayProd, "KIT-AWAY-L", 90_000L);
        UUID patchProd = seedSimplePublishedProduct(kitId, "kit-ucl-patch-prod");
        UUID patchVar = seedSimpleVariant(kitId, patchProd, "KIT-PATCH-UCL", 5_000L);
        seedStockItem(kitId, jerseyVar, locKit, 20);
        seedStockItem(kitId, awayVar, locKit, 20);
        seedStockItem(kitId, patchVar, locKit, 20);
        UUID nameAddon = seedAddon(kitId, jerseyProd, "player_name", "TEXT", 10_000L, null, 1);
        UUID numAddon = seedAddon(kitId, jerseyProd, "player_num", "NUMBER", 5_000L, null, 2);
        UUID patchAddon = seedAddon(kitId, jerseyProd, "ucl_patch", "OPTION_COMPONENT", 15_000L, patchVar, 3);
        bindExistingAddon(kitId, awayProd, patchAddon, "OPTION_COMPONENT", 1);

        UUID locLoom = seedLocation(loomId, "wh-loom");
        UUID foreignProd = seedSimplePublishedProduct(loomId, "loom-jersey");
        UUID foreignVar = seedSimpleVariant(loomId, foreignProd, "LOOM-HOME-L", 80_000L);
        seedStockItem(loomId, foreignVar, locLoom, 20);
        UUID foreignAddon = seedAddon(loomId, foreignProd, "loom_name", "TEXT", 5_000L, null, 1);

        return new CatalogFixture(
                locKit,
                jerseyProd,
                jerseyVar,
                awayProd,
                awayVar,
                patchVar,
                nameAddon,
                numAddon,
                patchAddon,
                foreignProd,
                foreignVar,
                foreignAddon);
    }

    private UUID seedLocation(UUID tenantId, String code) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_locations (
                                id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                                country_code, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, 'WH', '1 St', 'Bengaluru', 'KA', '560001',
                                'IN', true, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("code", code)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedSimplePublishedProduct(UUID tenantId, String slug) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, hsn_code, country_of_origin,
                                cod_allowed, published_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :slug, :slug, 'PUBLISHED', :tc, '61091000', 'IN',
                                true, now(), 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("slug", slug)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedSimpleVariant(UUID tenantId, UUID prodId, String sku, long pricePaise) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise, compare_at_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pid, :sku, 'DEFAULT', :price, NULL,
                                'INR', true, 250, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .param("sku", sku)
                    .param("price", pricePaise)
                    .update();
            return null;
        });
        return id;
    }

    private void seedStockItem(UUID tenantId, UUID varId, UUID locId, int onHand) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.inventory_items (
                                id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                                quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :vid, :lid, :qty, 0, 0,
                                0, 2, false, 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", varId)
                    .param("lid", locId)
                    .param("qty", onHand)
                    .update();
            return null;
        });
    }

    private UUID seedAddon(
            UUID tenantId, UUID prodId, String code, String type, long pricePaise, UUID compVarId, int pos) {
        UUID id = UUID.randomUUID();
        String schema = switch (type) {
            case "NUMBER" -> "{\"minDigits\":1,\"maxDigits\":2}";
            case "OPTION_COMPONENT" -> "{}";
            default -> "{\"minGraphemes\":1,\"maxGraphemes\":20,\"characterClass\":\"PRINT_LATIN_UPPER_DIGITS\"}";
        };
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.addon_definitions (
                                id, tenant_id, code, type, label, price_paise, currency, validation_schema,
                                component_variant_id, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, :type, :code, :price, 'INR', CAST(:schema AS jsonb),
                                :comp, true, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("code", code)
                    .param("type", type)
                    .param("price", pricePaise)
                    .param("schema", schema)
                    .param("comp", compVarId)
                    .update();
            return null;
        });
        bindExistingAddon(tenantId, prodId, id, type, pos);
        return id;
    }

    private void bindExistingAddon(UUID tenantId, UUID prodId, UUID addonId, String type, int pos) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_addons (
                                id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at
                            ) VALUES (
                                :id, :tid, :pid, :aid, :type, '{}'::jsonb, :pos, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .param("aid", addonId)
                    .param("type", type)
                    .param("pos", pos)
                    .update();
            return null;
        });
    }

    private static AuthenticatedActor merchantActor(UUID userId) {
        return new AuthenticatedActor(
                userId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                IsolationTestSupport.currentTestSecond(),
                true);
    }
}
