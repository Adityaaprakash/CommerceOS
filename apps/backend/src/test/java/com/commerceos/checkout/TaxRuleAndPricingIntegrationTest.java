package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.PricingCalculator;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingDiscountInput;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.application.TaxRuleDtos.CreateTaxRuleRequest;
import com.commerceos.checkout.application.TaxRuleService;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.StateTaxComponentType;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.SupplyType;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.TaxRuleStatus;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.PlatformSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantSettingsDtos.UpdateMerchantSettingsRequest;
import com.commerceos.tenancy.application.TenantSettingsService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end PostgreSQL, MockMvc API, RBAC, audit, and cross-tenant isolation integration suite
 * for Phase 5A merchant GST settings, tax rules, and {@link PricingCalculator}.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class TaxRuleAndPricingIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7mK2wN9p";
    private static final String MIGRATION_PW = "TestMigPw_4cV8qR1x";
    private static final String RUNTIME_PW = "TestAppPw_6zH3bT5y";
    private static final String MFA_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CONTROL_TOKEN = IsolationTestSupport.randomSecretBase64();
    private static final Instant FIXED_NOW = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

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
        registry.add("commerceos.auth.mfa-encryption-key", () -> MFA_KEY_B64);
        registry.add("commerceos.auth.csrf-hmac-key", () -> CSRF_KEY_B64);
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_B64);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CONTROL_TOKEN);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private PricingCalculator pricingCalculator;

    @Autowired
    private TaxRuleService taxRuleService;

    @Autowired
    private TenantSettingsService tenantSettingsService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState(FIXED_NOW);
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void merchantCodSettingRequiresAuthorizedVersionedUpdate() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cod.settings@commerceos.test");
        var tenant = s.kitroom().tenantId();
        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/settings", tenant, s.kitroomOwner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.codEnabled").value(false));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings", tenant, s.kitroomOwner(), "\"1\"", Map.of("codEnabled", true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.codEnabled").value(true))
                .andExpect(header().string("ETag", "\"2\""));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings", tenant, s.kitroomOwner(), "\"1\"", Map.of("codEnabled", false)))
                .andExpect(status().isPreconditionFailed());
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings", tenant, s.loomcraftOwner(), "\"2\"", Map.of("codEnabled", false)))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/settings", s.loomcraft().tenantId(), s.loomcraftOwner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.codEnabled").value(false));
    }

    @Test
    void merchantGstSettingsValidationIfMatchAuditAndAuthorization() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("gst.set@commerceos.test");
        StoreFixture kit = s.kitroom();
        MerchantSessionFixture kitOwner = s.kitroomOwner();

        MvcResult getSettingsRes = suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/settings", kit.tenantId(), kitOwner))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.gstRegistrationType").value("UNREGISTERED"))
                .andExpect(jsonPath("$.taxInclusivePricing").value(true))
                .andExpect(jsonPath("$.version").value(1))
                .andReturn();
        assertThat(getSettingsRes.getResponse().getHeader("Cache-Control")).contains("no-store");

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        null,
                        Map.of("taxInclusivePricing", false)))
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        "\"99\"",
                        Map.of("taxInclusivePricing", false)))
                .andExpect(status().isPreconditionFailed());

        String kaGstin = validGstin("29ABCDE1234F1Z");
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        "\"1\"",
                        Map.of(
                                "gstRegistrationType", "REGULAR",
                                "gstin", "29ABCDE1234F1Z0",
                                "registeredStateCode", "29")))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        "\"1\"",
                        Map.of("gstRegistrationType", "REGULAR", "gstin", kaGstin, "registeredStateCode", "MH")))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        "\"1\"",
                        Map.of("gstRegistrationType", "UNREGISTERED", "gstin", kaGstin)))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        "\"1\"",
                        Map.of("unknownPriceOverride", 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        "\"1\"",
                        Map.of(
                                "gstRegistrationType",
                                "REGULAR",
                                "gstin",
                                kaGstin.toLowerCase(),
                                "registeredStateCode",
                                "KA",
                                "taxInclusivePricing",
                                false)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.gstRegistrationType").value("REGULAR"))
                .andExpect(jsonPath("$.gstin").value(kaGstin))
                .andExpect(jsonPath("$.registeredStateCode").value("29"))
                .andExpect(jsonPath("$.taxInclusivePricing").value(false))
                .andExpect(jsonPath("$.version").value(2));

        String auditDiff = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("""
                                SELECT safe_diff::text
                                FROM public.audit_logs
                                WHERE tenant_id = :tid AND action = 'TENANT_SETTINGS_UPDATED'
                                ORDER BY occurred_at DESC LIMIT 1
                                """)
                        .param("tid", kit.tenantId())
                        .query(String.class)
                        .single());
        assertThat(auditDiff).doesNotContain(kaGstin).contains("29**********");
    }

    @Test
    void merchantTaxRulesLifecycleOverlapPaginationTamperAndRbacMatrix() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("gst.rules@commerceos.test");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();
        MerchantSessionFixture kitOwner = s.kitroomOwner();
        MerchantSessionFixture loomOwner = s.loomcraftOwner();

        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/tax-rules",
                        kit.tenantId(),
                        kitOwner,
                        Map.of(
                                "taxClass",
                                "STANDARD",
                                "gstRateBps",
                                1200,
                                "effectiveFrom",
                                FIXED_NOW.toString(),
                                "overrideTotalPaise",
                                100)))
                .andExpect(status().isBadRequest());
        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/tax-rules",
                        kit.tenantId(),
                        kitOwner,
                        Map.of("taxClass", "EXEMPT", "gstRateBps", 500, "effectiveFrom", FIXED_NOW.toString())))
                .andExpect(status().isUnprocessableContent());

        MvcResult draftCreate = suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/tax-rules",
                        kit.tenantId(),
                        kitOwner,
                        Map.of(
                                "taxClass",
                                "STANDARD",
                                "hsnCode",
                                "61091000",
                                "minUnitPricePaise",
                                0,
                                "maxUnitPricePaise",
                                100_000,
                                "gstRateBps",
                                500,
                                "effectiveFrom",
                                FIXED_NOW.minusSeconds(3600).toString(),
                                "status",
                                "DRAFT")))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andReturn();
        UUID rule1Id = UUID.fromString(jsonMapper
                .readTree(draftCreate.getResponse().getContentAsString())
                .path("id")
                .asString());

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/tax-rules/" + rule1Id,
                        kit.tenantId(),
                        kitOwner,
                        "\"1\"",
                        Map.of("gstRateBps", 1200, "status", "ACTIVE")))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.gstRateBps").value(1200));

        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/tax-rules",
                        kit.tenantId(),
                        kitOwner,
                        Map.of(
                                "taxClass",
                                "STANDARD",
                                "hsnCode",
                                "61091000",
                                "minUnitPricePaise",
                                50_000,
                                "maxUnitPricePaise",
                                150_000,
                                "gstRateBps",
                                1800,
                                "effectiveFrom",
                                FIXED_NOW.toString())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        verifyAlreadyEffectiveImmutabilityAndArchive(kit.tenantId(), kitOwner, rule1Id);
        verifyPaginationCursorAndCrossTenantIsolation(kit.tenantId(), kitOwner, loom.tenantId(), loomOwner, rule1Id);
        verifyNonOwnerRolesAndOtherAudiencesDenied(s, kit, rule1Id);
    }

    @Test
    void authoritativePricingCalculatorResolvesCatalogAddonsUnregisteredAndRegularGst() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("pricing.e2e1@commerceos.test");
        StoreFixture kit = s.kitroom();

        UUID kitLocId = seedStockLocation(kit.tenantId(), "KA");
        UUID kitProduct = seedProduct(kit.tenantId(), "kit-home-26", "PUBLISHED", ProductTaxClass.STANDARD, "61091000");
        UUID kitVariant = seedVariant(kit.tenantId(), kitProduct, "KIT-HOME-M", 129_900L, 199_900L);
        UUID patchProduct =
                seedProduct(kit.tenantId(), "league-patch", "PUBLISHED", ProductTaxClass.STANDARD, "61091000");
        UUID patchVariant = seedVariant(kit.tenantId(), patchProduct, "PATCH-UCL", 50_000L, null);
        seedInventoryItem(kit.tenantId(), kitVariant, kitLocId, 20);
        seedInventoryItem(kit.tenantId(), patchVariant, kitLocId, 20);

        UUID textAddon = seedAddon(kit.tenantId(), kitProduct, "print-name", "TEXT", 10_000L, null, 0);
        UUID numAddon = seedAddon(kit.tenantId(), kitProduct, "print-number", "NUMBER", 10_000L, null, 1);
        UUID patchAddon =
                seedAddon(kit.tenantId(), kitProduct, "ucl-patch", "OPTION_COMPONENT", 10_000L, patchVariant, 2);

        UUID kitCustomerId = findSingleCustomerId(kit.tenantId());
        UUID kitKaAddress = seedAddress(kit.tenantId(), kitCustomerId, "KA");
        UUID kitMhAddress = seedAddress(kit.tenantId(), kitCustomerId, "MH");

        // 1. UNREGISTERED default -> zero GST, compareAt ignored, OPTION_COMPONENT not double-charged, "07" preserved.
        PricingResult unregRes = pricingCalculator.calculate(new PricingCommand(
                kit.tenantId(),
                PricingCalculationMode.CHECKOUT,
                List.of(new PricingLineCommand(
                        "l1",
                        kitProduct,
                        kitVariant,
                        2,
                        List.of(
                                new AddonSelectionInput(textAddon, "ROHAN"),
                                new AddonSelectionInput(numAddon, "07"),
                                new AddonSelectionInput(patchAddon, "SELECTED")))),
                kitCustomerId,
                kitKaAddress,
                null,
                PricingDiscountInput.none(),
                FIXED_NOW));
        assertThat(unregRes.lines().getFirst().configuredUnitPrice()).isEqualTo(Money.inr(159_900L));
        assertThat(unregRes.lines().getFirst().extendedLineAmount()).isEqualTo(Money.inr(319_800L));
        assertThat(unregRes.lines().getFirst().addons().stream()
                        .filter(a -> "print-number".equals(a.code()))
                        .findFirst()
                        .orElseThrow()
                        .normalizedValue())
                .isEqualTo("07");
        assertThat(unregRes.totalGst()).isEqualTo(Money.zeroInr());
        assertThat(unregRes.finalPayableAmount()).isEqualTo(Money.inr(319_800L));
        assertThat(countStockReservations(kit.tenantId())).isZero();

        // 2. REGULAR missing rule -> TAX_CONFIGURATION_MISSING; once rule created -> intra CGST+SGST & inter IGST.
        AuthenticatedActor kitOwnerActor = merchantActor(s.kitroomOwner().userId());
        tenantSettingsService.updateSettings(
                kitOwnerActor,
                kit.tenantId(),
                1L,
                new UpdateMerchantSettingsRequest(
                        null,
                        null,
                        null,
                        null,
                        null,
                        GstRegistrationType.REGULAR,
                        validGstin("29ABCDE1234F1Z"),
                        null,
                        "29",
                        null,
                        false,
                        null,
                        null));
        assertThatThrownBy(() -> pricingCalculator.calculate(new PricingCommand(
                        kit.tenantId(),
                        PricingCalculationMode.CHECKOUT,
                        List.of(new PricingLineCommand("l1", kitProduct, kitVariant, 1, List.of())),
                        kitCustomerId,
                        kitKaAddress,
                        null,
                        PricingDiscountInput.none(),
                        FIXED_NOW)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.TAX_CONFIGURATION_MISSING);

        taxRuleService.createTaxRule(
                kitOwnerActor,
                kit.tenantId(),
                new CreateTaxRuleRequest(
                        ProductTaxClass.STANDARD,
                        "6109",
                        0L,
                        null,
                        1200,
                        FIXED_NOW.minusSeconds(60),
                        null,
                        TaxRuleStatus.ACTIVE));

        PricingResult intra = pricingCalculator.calculate(new PricingCommand(
                kit.tenantId(),
                PricingCalculationMode.CHECKOUT,
                List.of(new PricingLineCommand("l1", kitProduct, kitVariant, 1, List.of())),
                kitCustomerId,
                kitKaAddress,
                null,
                PricingDiscountInput.none(),
                FIXED_NOW));
        assertThat(intra.placeOfSupply().supplyType()).isEqualTo(SupplyType.INTRA_STATE);
        assertThat(intra.placeOfSupply().stateComponentType()).isEqualTo(StateTaxComponentType.SGST);
        assertThat(intra.totalCgst()).isEqualTo(Money.inr(7_794L));
        assertThat(intra.totalSgst()).isEqualTo(Money.inr(7_794L));
        assertThat(intra.finalPayableAmount()).isEqualTo(Money.inr(145_488L));

        PricingResult inter = pricingCalculator.calculate(new PricingCommand(
                kit.tenantId(),
                PricingCalculationMode.CHECKOUT,
                List.of(new PricingLineCommand("l1", kitProduct, kitVariant, 1, List.of())),
                kitCustomerId,
                kitMhAddress,
                null,
                PricingDiscountInput.none(),
                FIXED_NOW));
        assertThat(inter.placeOfSupply().supplyType()).isEqualTo(SupplyType.INTER_STATE);
        assertThat(inter.totalIgst()).isEqualTo(Money.inr(15_588L));
    }

    @Test
    void authoritativePricingCalculatorEnforcesUtgstCompositionEligibilityAndCrossTenantIsolation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("pricing.e2e2@commerceos.test");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();

        seedStockLocation(kit.tenantId(), "KA");
        seedStockLocation(loom.tenantId(), "04");
        UUID kitProduct = seedProduct(kit.tenantId(), "kit-home-26", "PUBLISHED", ProductTaxClass.STANDARD, "61091000");
        UUID kitDraftProduct = seedProduct(kit.tenantId(), "kit-draft", "DRAFT", ProductTaxClass.STANDARD, "61091000");
        UUID kitVariant = seedVariant(kit.tenantId(), kitProduct, "KIT-HOME-M", 129_900L, 199_900L);
        UUID kitDraftVariant = seedVariant(kit.tenantId(), kitDraftProduct, "KIT-DRAFT-M", 99_900L, null);
        UUID loomProduct = seedProduct(loom.tenantId(), "loom-bag", "PUBLISHED", ProductTaxClass.STANDARD, "42022210");
        UUID loomVariant = seedVariant(loom.tenantId(), loomProduct, "LOOM-BAG-1", 80_000L, null);

        UUID kitCustomerId = findSingleCustomerId(kit.tenantId());
        UUID kitKaAddress = seedAddress(kit.tenantId(), kitCustomerId, "KA");
        UUID kitMhAddress = seedAddress(kit.tenantId(), kitCustomerId, "MH");
        UUID loomCustomerId = findSingleCustomerId(loom.tenantId());
        UUID loomChAddress = seedAddress(loom.tenantId(), loomCustomerId, "CH");

        // 1. UTGST (Chandigarh 04) on Loomcraft + COMPOSITION intra-state vs inter-state rejection on Kitroom.
        AuthenticatedActor loomOwnerActor = merchantActor(s.loomcraftOwner().userId());
        tenantSettingsService.updateSettings(
                loomOwnerActor,
                loom.tenantId(),
                1L,
                new UpdateMerchantSettingsRequest(
                        null,
                        null,
                        null,
                        null,
                        null,
                        GstRegistrationType.REGULAR,
                        validGstin("04ABCDE1234F1Z"),
                        null,
                        "04",
                        null,
                        false,
                        null,
                        null));
        taxRuleService.createTaxRule(
                loomOwnerActor,
                loom.tenantId(),
                new CreateTaxRuleRequest(
                        ProductTaxClass.STANDARD,
                        null,
                        0L,
                        null,
                        1800,
                        FIXED_NOW.minusSeconds(60),
                        null,
                        TaxRuleStatus.ACTIVE));
        PricingResult utgstRes = pricingCalculator.calculate(new PricingCommand(
                loom.tenantId(),
                PricingCalculationMode.CHECKOUT,
                List.of(new PricingLineCommand("u1", loomProduct, loomVariant, 1, List.of())),
                loomCustomerId,
                loomChAddress,
                null,
                PricingDiscountInput.none(),
                FIXED_NOW));
        assertThat(utgstRes.placeOfSupply().stateComponentType()).isEqualTo(StateTaxComponentType.UTGST);
        assertThat(utgstRes.totalCgst()).isEqualTo(Money.inr(7_200L));
        assertThat(utgstRes.totalUtgst()).isEqualTo(Money.inr(7_200L));
        assertThat(utgstRes.totalSgst()).isEqualTo(Money.zeroInr());

        AuthenticatedActor kitOwnerActor = merchantActor(s.kitroomOwner().userId());
        tenantSettingsService.updateSettings(
                kitOwnerActor,
                kit.tenantId(),
                1L,
                new UpdateMerchantSettingsRequest(
                        null,
                        null,
                        null,
                        null,
                        null,
                        GstRegistrationType.COMPOSITION,
                        validGstin("29ABCDE1234F1Z"),
                        null,
                        "29",
                        null,
                        false,
                        null,
                        null));
        PricingResult compIntra = pricingCalculator.calculate(new PricingCommand(
                kit.tenantId(),
                PricingCalculationMode.CHECKOUT,
                List.of(new PricingLineCommand("c1", kitProduct, kitVariant, 1, List.of())),
                kitCustomerId,
                kitKaAddress,
                null,
                PricingDiscountInput.none(),
                FIXED_NOW));
        assertThat(compIntra.totalGst()).isEqualTo(Money.zeroInr());
        assertThat(compIntra.finalPayableAmount()).isEqualTo(Money.inr(129_900L));
        assertThatThrownBy(() -> pricingCalculator.calculate(new PricingCommand(
                        kit.tenantId(),
                        PricingCalculationMode.CHECKOUT,
                        List.of(new PricingLineCommand("c2", kitProduct, kitVariant, 1, List.of())),
                        kitCustomerId,
                        kitMhAddress,
                        null,
                        PricingDiscountInput.none(),
                        FIXED_NOW)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.UNSUPPORTED_TAX_SCENARIO);

        // 2. DRAFT eligibility, cross-tenant product/address rejection, and outer TX rollback.
        verifyEligibilityCrossTenantAndRollback(
                kit.tenantId(),
                kitOwnerActor,
                kitProduct,
                kitVariant,
                kitDraftProduct,
                kitDraftVariant,
                kitCustomerId,
                kitKaAddress,
                loom.tenantId(),
                loomProduct,
                loomVariant,
                loomChAddress);
    }

    private void verifyAlreadyEffectiveImmutabilityAndArchive(UUID tenantId, MerchantSessionFixture owner, UUID ruleId)
            throws Exception {
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/tax-rules/" + ruleId, tenantId, owner, "\"2\"", Map.of("gstRateBps", 1800)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/tax-rules/" + ruleId,
                        tenantId,
                        owner,
                        "\"2\"",
                        Map.of("effectiveTo", FIXED_NOW.plusSeconds(3600).toString())))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"3\""));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/tax-rules/" + ruleId, tenantId, owner, "\"3\"", Map.of("status", "ARCHIVED")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ARCHIVED"));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/tax-rules/" + ruleId, tenantId, owner, "\"4\"", Map.of("status", "ACTIVE")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
    }

    private void verifyPaginationCursorAndCrossTenantIsolation(
            UUID kitId, MerchantSessionFixture kitOwner, UUID loomId, MerchantSessionFixture loomOwner, UUID kitRuleId)
            throws Exception {
        for (int i = 0; i < 3; i++) {
            suite.mockMvc()
                    .perform(merchantPost(
                            "/api/v1/merchant/tax-rules",
                            kitId,
                            kitOwner,
                            Map.of(
                                    "taxClass",
                                    "REDUCED",
                                    "minUnitPricePaise",
                                    i * 10_000L,
                                    "maxUnitPricePaise",
                                    i * 10_000L + 9_999L,
                                    "gstRateBps",
                                    500,
                                    "effectiveFrom",
                                    FIXED_NOW.toString())))
                    .andExpect(status().isCreated());
        }
        MvcResult page1 = suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/tax-rules?taxClass=REDUCED&limit=2", kitId, kitOwner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        String cursor = jsonMapper
                .readTree(page1.getResponse().getContentAsString())
                .path("nextCursor")
                .asString();
        suite.mockMvc()
                .perform(merchantGet(
                        "/api/v1/merchant/tax-rules?taxClass=REDUCED&limit=2&cursor=" + cursor, kitId, kitOwner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false));
        suite.mockMvc()
                .perform(merchantGet(
                        "/api/v1/merchant/tax-rules?taxClass=REDUCED&cursor=" + cursor + "x", kitId, kitOwner))
                .andExpect(status().isBadRequest());
        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/tax-rules?taxClass=STANDARD&cursor=" + cursor, kitId, kitOwner))
                .andExpect(status().isBadRequest());
        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/tax-rules?taxClass=REDUCED&cursor=" + cursor, loomId, loomOwner))
                .andExpect(status().isBadRequest());
        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/tax-rules/" + kitRuleId, loomId, loomOwner))
                .andExpect(status().isNotFound());
    }

    private void verifyEligibilityCrossTenantAndRollback(
            UUID kitId,
            AuthenticatedActor kitOwnerActor,
            UUID kitProduct,
            UUID kitVariant,
            UUID kitDraftProduct,
            UUID kitDraftVariant,
            UUID kitCustomerId,
            UUID kitKaAddress,
            UUID loomId,
            UUID loomProduct,
            UUID loomVariant,
            UUID loomChAddress) {
        assertThatThrownBy(() -> pricingCalculator.calculate(new PricingCommand(
                        kitId,
                        PricingCalculationMode.CHECKOUT,
                        List.of(new PricingLineCommand("d1", kitDraftProduct, kitDraftVariant, 1, List.of())),
                        kitCustomerId,
                        kitKaAddress,
                        null,
                        PricingDiscountInput.none(),
                        FIXED_NOW)))
                .isInstanceOf(CommerceOsException.class);
        PricingResult preview = pricingCalculator.calculate(new PricingCommand(
                kitId,
                PricingCalculationMode.MERCHANT_PREVIEW,
                List.of(new PricingLineCommand("d1", kitDraftProduct, kitDraftVariant, 1, List.of())),
                null,
                null,
                null,
                PricingDiscountInput.none(),
                FIXED_NOW));
        assertThat(preview.authoritative()).isFalse();

        PricingResult regularPreview = pricingCalculator.calculate(new PricingCommand(
                loomId,
                PricingCalculationMode.MERCHANT_PREVIEW,
                List.of(new PricingLineCommand("rp1", loomProduct, loomVariant, 1, List.of())),
                null,
                null,
                null,
                PricingDiscountInput.none(),
                FIXED_NOW));
        assertThat(regularPreview.authoritative()).isFalse();
        assertThat(regularPreview.lines().getFirst().taxBreakdown().taxEstimated())
                .isTrue();

        assertThatThrownBy(() -> pricingCalculator.calculate(new PricingCommand(
                        kitId,
                        PricingCalculationMode.CHECKOUT,
                        List.of(new PricingLineCommand("x1", loomProduct, loomVariant, 1, List.of())),
                        kitCustomerId,
                        kitKaAddress,
                        null,
                        PricingDiscountInput.none(),
                        FIXED_NOW)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> pricingCalculator.calculate(new PricingCommand(
                        kitId,
                        PricingCalculationMode.CHECKOUT,
                        List.of(new PricingLineCommand("x2", kitProduct, kitVariant, 1, List.of())),
                        kitCustomerId,
                        loomChAddress,
                        null,
                        PricingDiscountInput.none(),
                        FIXED_NOW)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.NOT_FOUND);

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> tx.execute(status -> {
                    taxRuleService.createTaxRule(
                            kitOwnerActor,
                            kitId,
                            new CreateTaxRuleRequest(
                                    ProductTaxClass.REDUCED,
                                    null,
                                    0L,
                                    null,
                                    500,
                                    FIXED_NOW,
                                    null,
                                    TaxRuleStatus.ACTIVE));
                    throw new IllegalStateException("Forced rollback");
                }))
                .isInstanceOf(IllegalStateException.class);
        Integer reducedCount = suite.executeInTrustedTenantTx(
                kitId,
                () -> jdbcClient
                        .sql("SELECT count(*)::int FROM public.tax_rules WHERE tax_class = 'REDUCED'")
                        .query(Integer.class)
                        .single());
        assertThat(reducedCount).isZero();
    }

    @Test
    void compositionSettingsPartialUpdatePreservation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("gst.bounds@commerceos.test");
        StoreFixture kit = s.kitroom();
        MerchantSessionFixture kitOwner = s.kitroomOwner();
        String kaGstin = validGstin("29ABCDE1234F1Z");

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        "\"1\"",
                        Map.of(
                                "legalName",
                                "Kitroom Custom Sports",
                                "supportEmail",
                                "tax-ops@kitroom.test",
                                "gstRegistrationType",
                                "COMPOSITION",
                                "gstin",
                                kaGstin,
                                "registeredStateCode",
                                "KA",
                                "taxInclusivePricing",
                                false)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.gstRegistrationType").value("COMPOSITION"))
                .andExpect(jsonPath("$.legalName").value("Kitroom Custom Sports"));

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        "\"2\"",
                        Map.of("taxInclusivePricing", true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.gstRegistrationType").value("COMPOSITION"))
                .andExpect(jsonPath("$.gstin").value(kaGstin))
                .andExpect(jsonPath("$.legalName").value("Kitroom Custom Sports"))
                .andExpect(jsonPath("$.supportEmail").value("tax-ops@kitroom.test"));

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/settings",
                        kit.tenantId(),
                        kitOwner,
                        "\"3\"",
                        Map.of("gstRegistrationType", "COMPOSITION", "registeredStateCode", "ZZ")))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void adjacentPriceBandsAndExpiredRuleReopenGuard() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("gst.bands@commerceos.test");
        StoreFixture kit = s.kitroom();
        MerchantSessionFixture kitOwner = s.kitroomOwner();

        // Adjacent price bands [0, 99999] and [100000, null] succeed; overlapping [99999, 120000] conflicts.
        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/tax-rules",
                        kit.tenantId(),
                        kitOwner,
                        Map.of(
                                "taxClass",
                                "STANDARD",
                                "hsnCode",
                                "6109",
                                "minUnitPricePaise",
                                0,
                                "maxUnitPricePaise",
                                99_999,
                                "gstRateBps",
                                500,
                                "effectiveFrom",
                                FIXED_NOW.minusSeconds(3600).toString())))
                .andExpect(status().isCreated());
        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/tax-rules",
                        kit.tenantId(),
                        kitOwner,
                        Map.of(
                                "taxClass",
                                "STANDARD",
                                "hsnCode",
                                "6109",
                                "minUnitPricePaise",
                                100_000,
                                "gstRateBps",
                                1200,
                                "effectiveFrom",
                                FIXED_NOW.minusSeconds(3600).toString())))
                .andExpect(status().isCreated());
        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/tax-rules",
                        kit.tenantId(),
                        kitOwner,
                        Map.of(
                                "taxClass",
                                "STANDARD",
                                "hsnCode",
                                "6109",
                                "minUnitPricePaise",
                                99_999,
                                "maxUnitPricePaise",
                                120_000,
                                "gstRateBps",
                                1200,
                                "effectiveFrom",
                                FIXED_NOW.minusSeconds(3600).toString())))
                .andExpect(status().isConflict());
        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/tax-rules",
                        kit.tenantId(),
                        kitOwner,
                        Map.of("taxClass", "STANDARD", "gstRateBps", -1, "effectiveFrom", FIXED_NOW.toString())))
                .andExpect(status().isUnprocessableContent());

        // Expired ACTIVE rules cannot reopen via clearEffectiveTo or extend effectiveTo; only ARCHIVE works.
        MvcResult expiredRes = suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/tax-rules",
                        kit.tenantId(),
                        kitOwner,
                        Map.of(
                                "taxClass",
                                "STANDARD",
                                "hsnCode",
                                "6201",
                                "minUnitPricePaise",
                                0,
                                "gstRateBps",
                                1200,
                                "effectiveFrom",
                                FIXED_NOW.minusSeconds(7200).toString(),
                                "effectiveTo",
                                FIXED_NOW.minusSeconds(60).toString(),
                                "status",
                                "ACTIVE")))
                .andExpect(status().isCreated())
                .andReturn();
        UUID expiredId = UUID.fromString(jsonMapper
                .readTree(expiredRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/tax-rules/" + expiredId,
                        kit.tenantId(),
                        kitOwner,
                        "\"1\"",
                        Map.of("clearEffectiveTo", true)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/tax-rules/" + expiredId,
                        kit.tenantId(),
                        kitOwner,
                        "\"1\"",
                        Map.of("status", "ARCHIVED")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ARCHIVED"));
    }

    @Test
    void priceBandBoundaryWithAddonsPhase5BMixedEligibilityAndFailClosedErrors() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("gst.mixed5b@commerceos.test");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor kitOwner = merchantActor(s.kitroomOwner().userId());
        UUID kitCustomer = findSingleCustomerId(kit.tenantId());
        UUID kitKaAddr = seedAddress(kit.tenantId(), kitCustomer, "KA");
        UUID kitMhAddr = seedAddress(kit.tenantId(), kitCustomer, "MH");

        UUID jerseyProd = seedProduct(kit.tenantId(), "band-jersey", "PUBLISHED", ProductTaxClass.STANDARD, "61091000");
        UUID v99999 = seedVariant(kit.tenantId(), jerseyProd, "BAND-99999", 99_999L, null);
        UUID v90000 = seedVariant(kit.tenantId(), jerseyProd, "BAND-90000", 90_000L, null);
        UUID v100000 = seedVariant(kit.tenantId(), jerseyProd, "BAND-100000", 100_000L, null);
        UUID printAddon = seedAddon(kit.tenantId(), jerseyProd, "band-patch", "TEXT", 15_000L, null, 1);

        tenantSettingsService.updateSettings(
                kitOwner,
                kit.tenantId(),
                1L,
                new UpdateMerchantSettingsRequest(
                        null,
                        null,
                        null,
                        null,
                        null,
                        GstRegistrationType.REGULAR,
                        validGstin("29ABCDE1234F1Z"),
                        null,
                        "29",
                        null,
                        false,
                        null,
                        null));
        taxRuleService.createTaxRule(
                kitOwner,
                kit.tenantId(),
                new CreateTaxRuleRequest(
                        ProductTaxClass.STANDARD,
                        "6109",
                        0L,
                        99_999L,
                        500,
                        FIXED_NOW.minusSeconds(60),
                        null,
                        TaxRuleStatus.ACTIVE));
        taxRuleService.createTaxRule(
                kitOwner,
                kit.tenantId(),
                new CreateTaxRuleRequest(
                        ProductTaxClass.STANDARD,
                        "6109",
                        100_000L,
                        null,
                        1200,
                        FIXED_NOW.minusSeconds(60),
                        null,
                        TaxRuleStatus.ACTIVE));

        // Missing active origin stock location fails closed for CHECKOUT.
        assertThatThrownBy(() -> pricingCalculator.calculate(new PricingCommand(
                        kit.tenantId(),
                        PricingCalculationMode.CHECKOUT,
                        List.of(new PricingLineCommand("b0", jerseyProd, v99999, 1, List.of())),
                        kitCustomer,
                        kitKaAddr,
                        null,
                        PricingDiscountInput.none(),
                        FIXED_NOW)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.TAX_CONFIGURATION_MISSING);

        seedStockLocation(kit.tenantId(), "KA");

        // Provided destinationStateCode conflicting with owned customer address rejects deterministically.
        assertThatThrownBy(() -> pricingCalculator.calculate(new PricingCommand(
                        kit.tenantId(),
                        PricingCalculationMode.CHECKOUT,
                        List.of(new PricingLineCommand("b1", jerseyProd, v99999, 1, List.of())),
                        kitCustomer,
                        kitKaAddr,
                        "27",
                        PricingDiscountInput.none(),
                        FIXED_NOW)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        // Configured unit price crosses [0, 99999] -> [100000, null] via add-ons; order discount respects excluded
        // lines cleanly and yields identical totals regardless of cart line ordering.
        PricingLineCommand lLow =
                new PricingLineCommand("l-low", jerseyProd, v99999, 1, List.of(), Money.inr(4_999L), true);
        PricingLineCommand lCrossedByAddon = new PricingLineCommand(
                "l-addon",
                jerseyProd,
                v90000,
                1,
                List.of(new AddonSelectionInput(printAddon, "NO 10")),
                Money.zeroInr(),
                true);
        PricingLineCommand lExcluded =
                new PricingLineCommand("l-excl", jerseyProd, v100000, 1, List.of(), Money.zeroInr(), false);

        PricingResult forward = pricingCalculator.calculate(new PricingCommand(
                kit.tenantId(),
                PricingCalculationMode.CHECKOUT,
                List.of(lLow, lCrossedByAddon, lExcluded),
                kitCustomer,
                kitMhAddr,
                null,
                new PricingDiscountInput(Money.inr(20_000L), "COUPON-5B"),
                FIXED_NOW));
        PricingResult reversed = pricingCalculator.calculate(new PricingCommand(
                kit.tenantId(),
                PricingCalculationMode.CHECKOUT,
                List.of(lExcluded, lCrossedByAddon, lLow),
                kitCustomer,
                kitMhAddr,
                null,
                new PricingDiscountInput(Money.inr(20_000L), "COUPON-5B"),
                FIXED_NOW));

        assertThat(forward.lines().get(0).taxBreakdown().gstRateBps()).isEqualTo(500);
        assertThat(forward.lines().get(1).configuredUnitPrice()).isEqualTo(Money.inr(105_000L));
        assertThat(forward.lines().get(1).taxBreakdown().gstRateBps()).isEqualTo(1200);
        assertThat(forward.lines().get(2).allocatedOrderDiscountAmount()).isEqualTo(Money.zeroInr());
        assertThat(forward.totalOrderDiscount()).isEqualTo(Money.inr(20_000L));
        assertThat(forward.totalTaxableAmount().plus(forward.totalGst())).isEqualTo(forward.finalPayableAmount());
        assertThat(reversed.finalPayableAmount()).isEqualTo(forward.finalPayableAmount());
        assertThat(reversed.totalIgst()).isEqualTo(forward.totalIgst());
    }

    private void verifyNonOwnerRolesAndOtherAudiencesDenied(DualTenantScenario s, StoreFixture kit, UUID ruleId)
            throws Exception {
        MerchantSessionFixture owner = s.kitroomOwner();
        for (SystemRole role :
                List.of(SystemRole.MANAGER, SystemRole.FINANCE, SystemRole.CATALOG, SystemRole.FULFILMENT)) {
            suite.clearRedisRateLimitKeys();
            String email = role.name().toLowerCase() + ".tax@commerceos.test";
            MerchantSessionFixture staff =
                    suite.enrollMfa(suite.registerAndVerifyMerchant(email, "StaffTax!2026X", role.name() + " Staff"));
            suite.inviteAndAccept(owner, kit.tenantId(), email, role, List.of(), staff);

            suite.mockMvc()
                    .perform(merchantGet("/api/v1/merchant/tax-rules", kit.tenantId(), staff))
                    .andExpect(status().isForbidden());
            suite.mockMvc()
                    .perform(merchantPost(
                            "/api/v1/merchant/tax-rules",
                            kit.tenantId(),
                            staff,
                            Map.of("taxClass", "STANDARD", "gstRateBps", 1200, "effectiveFrom", FIXED_NOW.toString())))
                    .andExpect(status().isForbidden());
            suite.mockMvc()
                    .perform(merchantGet("/api/v1/merchant/settings", kit.tenantId(), staff))
                    .andExpect(status().isForbidden());
            suite.mockMvc()
                    .perform(merchantPatch(
                            "/api/v1/merchant/settings",
                            kit.tenantId(),
                            staff,
                            "\"2\"",
                            Map.of("taxInclusivePricing", true)))
                    .andExpect(status().isForbidden());
        }

        suite.mockMvc()
                .perform(get("/api/v1/merchant/tax-rules")
                        .header("Origin", s.kitroom().storefrontOrigin())
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(s.kitroomShopper().sessionCookie()))
                .andExpect(status().isForbidden());
        PlatformSessionFixture plat = s.platformRequester();
        suite.mockMvc()
                .perform(get("/api/v1/merchant/tax-rules")
                        .header("Origin", TenantIsolationSuite.PLATFORM_ORIGIN)
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(plat.sessionCookie()))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(get("/api/v1/merchant/tax-rules/" + ruleId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kit.tenantId().toString()))
                .andExpect(status().isUnauthorized());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/tax-rules")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());
    }

    private UUID findSingleCustomerId(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.customers WHERE tenant_id = :tid LIMIT 1")
                        .param("tid", tenantId)
                        .query(UUID.class)
                        .single());
    }

    private int countStockReservations(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*)::int FROM public.stock_reservations")
                        .query(Integer.class)
                        .single());
    }

    private UUID seedStockLocation(UUID tenantId, String stateCode) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_locations (
                                id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                                country_code, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'wh-main', 'Main Warehouse', '1 Industrial Rd', 'City', :state, '560001',
                                'IN', true, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("state", stateCode)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedProduct(UUID tenantId, String slug, String status, ProductTaxClass taxClass, String hsn) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, hsn_code, country_of_origin,
                                cod_allowed, published_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :title, :slug, :status, :taxClass, :hsn, 'IN',
                                true, CASE WHEN :status = 'PUBLISHED' THEN now() ELSE NULL END, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("title", "Product " + slug)
                    .param("slug", slug)
                    .param("status", status)
                    .param("taxClass", taxClass.name())
                    .param("hsn", hsn)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedVariant(UUID tenantId, UUID productId, String sku, long pricePaise, Long compareAtPaise) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise, compare_at_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pid, :sku, :sig, :price, :compareAt,
                                'INR', true, 250, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("sku", sku)
                    .param("sig", "DEFAULT-" + sku)
                    .param("price", pricePaise)
                    .param("compareAt", compareAtPaise)
                    .update();
            return null;
        });
        return id;
    }

    private void seedInventoryItem(UUID tenantId, UUID variantId, UUID locationId, int onHand) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.inventory_items (
                                id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                                quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :vid, :lid, :onHand, 0, 0,
                                0, 5, false, 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", variantId)
                    .param("lid", locationId)
                    .param("onHand", onHand)
                    .update();
            return null;
        });
    }

    private UUID seedAddon(
            UUID tenantId,
            UUID productId,
            String code,
            String type,
            long pricePaise,
            UUID componentVariantId,
            int pos) {
        UUID addonId = UUID.randomUUID();
        String schema = switch (type) {
            case "TEXT" ->
                "{\"minGraphemes\":1,\"maxGraphemes\":20,\"characterClass\":\"PRINT_LATIN_UPPER_DIGITS\",\"uppercaseFold\":true}";
            case "NUMBER" -> "{\"minDigits\":1,\"maxDigits\":2}";
            default -> "{}";
        };
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.addon_definitions (
                                id, tenant_id, code, type, label, price_paise, currency, validation_schema,
                                component_variant_id, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, :type, :label, :price, 'INR', CAST(:schema AS jsonb),
                                :compVid, true, 1, now(), now()
                            )
                            """)
                    .param("id", addonId)
                    .param("tid", tenantId)
                    .param("code", code)
                    .param("type", type)
                    .param("label", code)
                    .param("price", pricePaise)
                    .param("schema", schema)
                    .param("compVid", componentVariantId)
                    .update();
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
                    .param("pid", productId)
                    .param("aid", addonId)
                    .param("type", type)
                    .param("pos", pos)
                    .update();
            return null;
        });
        return addonId;
    }

    private UUID seedAddress(UUID tenantId, UUID customerId, String stateCode) {
        UUID addrId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.customer_addresses (
                                id, tenant_id, customer_id, recipient_name, phone, line1, city,
                                state_code, postal_code, country, default_flag, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :cid, 'Test Buyer', '9876543210', '12 Main Rd', 'City',
                                :state, '560001', 'IN', false, 1, now(), now()
                            )
                            """)
                    .param("id", addrId)
                    .param("tid", tenantId)
                    .param("cid", customerId)
                    .param("state", stateCode)
                    .update();
            return null;
        });
        return addrId;
    }

    private MockHttpServletRequestBuilder merchantGet(String path, UUID tenantId, MerchantSessionFixture session) {
        return get(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(session.sessionCookie());
    }

    private MockHttpServletRequestBuilder merchantPost(
            String path, UUID tenantId, MerchantSessionFixture session, Object body) throws Exception {
        return post(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", session.csrfToken())
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
    }

    private MockHttpServletRequestBuilder merchantPatch(
            String path, UUID tenantId, MerchantSessionFixture session, String ifMatch, Object body) throws Exception {
        MockHttpServletRequestBuilder req = patch(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", session.csrfToken())
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
        if (ifMatch != null) {
            req.header("If-Match", ifMatch);
        }
        return req;
    }

    private static AuthenticatedActor merchantActor(UUID userId) {
        return new AuthenticatedActor(
                userId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                FIXED_NOW,
                true);
    }

    private static String validGstin(String fourteenPrefix) {
        return fourteenPrefix + GstinValidator.computeCheckDigit(fourteenPrefix);
    }
}
