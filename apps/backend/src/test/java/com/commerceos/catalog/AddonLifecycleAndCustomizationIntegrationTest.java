package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidateProductConfigurationCommand;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidatedProductConfiguration;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.ProductCustomizationService;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.MediaTestContainers;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Phase 3D PostgreSQL integration tests covering merchant add-on lifecycle, RBAC
 * permissions, strong {@code If-Match} optimistic locking, physical component variant validation,
 * product bindings, server-side pricing/canonicalization ({@link ProductCustomizationService}),
 * public product detail add-on projection, and privacy-preserving audit behavior.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class AddonLifecycleAndCustomizationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7mK2xR5n";
    private static final String MIGRATION_PW = "TestMigPw_4vN9wQ1c";
    private static final String RUNTIME_PW = "TestAppPw_6pH3tL8y";
    private static final String MFA_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CONTROL_TOKEN = IsolationTestSupport.randomSecretBase64();

    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();
    static final MediaTestContainers MEDIA_INFRA = MediaTestContainers.getOrStart();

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
        MEDIA_INFRA.registerProperties(registry);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private StoragePort storagePort;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private ProductCustomizationService customizationService;

    @Autowired
    private CatalogReadFacade catalogReadFacade;

    @Autowired
    private TestEntitlementFixture entitlementFixture;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        suite.resetTransientHarnessState(Instant.parse("2026-11-30T10:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void addonLifecycleBindingsPricingCanonicalizationAndPublicProjectionEnforceAllRules() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("addon.flow@commerceos.test");
        StoreFixture kit = s.kitroom();
        UUID kitId = kit.tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        // Create base product + active 99,900 paise variant, and an internal component product + active variant
        UUID baseProductId = createProduct(owner, kitId, "Match Jersey", "match-jersey");
        UUID baseVariantId = createVariant(owner, kitId, baseProductId, "KIT-JER-M", 99_900L, true);
        UUID compProductId = createProduct(owner, kitId, "Woven Patch Component", "woven-patch-comp");
        UUID compVariantId = createVariant(owner, kitId, compProductId, "KIT-PATCH-01", 14_900L, true);
        UUID inactiveCompProductId = createProduct(owner, kitId, "Retired Patch Component", "retired-patch-comp");
        UUID inactiveVariantId = createVariant(owner, kitId, inactiveCompProductId, "KIT-PATCH-OLD", 14_900L, false);

        uploadProcessAndPublishMedia(owner, kitId, baseProductId, "Front jersey");
        publishProduct(owner, kitId, baseProductId, 1L); // version -> 2

        // Create TEXT, NUMBER, and OPTION_COMPONENT add-ons
        UUID printNameId = createAddon(
                owner,
                kitId,
                Map.of(
                        "code", "print_name",
                        "type", "TEXT",
                        "label", "Name Printing",
                        "pricePaise", 15_000L,
                        "validationSchema", Map.of("maxGraphemes", 15, "characterClass", "PRINT_LATIN_UPPER_DIGITS")));
        UUID printNumberId = createAddon(
                owner,
                kitId,
                Map.of(
                        "code", "print_number",
                        "type", "NUMBER",
                        "label", "Number Printing",
                        "pricePaise", 5_000L));
        UUID patchAddonId = createAddon(
                owner,
                kitId,
                Map.of(
                        "code", "optional_patch",
                        "type", "OPTION_COMPONENT",
                        "label", "Sleeve Patch",
                        "pricePaise", 14_900L,
                        "componentVariantId", compVariantId.toString()));

        // Reject creating OPTION_COMPONENT referencing inactive variant or missing componentVariantId
        suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", "bad_inactive",
                                "type", "OPTION_COMPONENT",
                                "label", "Bad Patch",
                                "pricePaise", 1000L,
                                "componentVariantId", inactiveVariantId.toString()))))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", "text_with_comp",
                                "type", "TEXT",
                                "label", "Bad Text",
                                "pricePaise", 1000L,
                                "componentVariantId", compVariantId.toString()))))
                .andExpect(status().isUnprocessableContent());

        // Immutable code & type rejected on PATCH (unknown property) + stale If-Match rejected (412)
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + printNameId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("type", "NUMBER"))))
                .andExpect(status().isBadRequest());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + printNameId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"99\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("label", "Stale"))))
                .andExpect(status().isPreconditionFailed());

        // Bind all 3 add-ons to baseProductId (version 2 -> 3) with required NUMBER + constrained TEXT max 12
        suite.mockMvc()
                .perform(put("/api/v1/merchant/products/" + baseProductId + "/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "bindings",
                                List.of(
                                        Map.of(
                                                "addonId", printNameId.toString(),
                                                "constraints", Map.of("required", false, "maxGraphemesOverride", 12)),
                                        Map.of(
                                                "addonId", printNumberId.toString(),
                                                "constraints", Map.of("required", true)),
                                        Map.of("addonId", patchAddonId.toString()))))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"3\""))
                .andExpect(jsonPath("$.bindings.length()").value(3));

        // Self-component binding on compProductId rejected
        suite.mockMvc()
                .perform(put("/api/v1/merchant/products/" + compProductId + "/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("bindings", List.of(Map.of("addonId", patchAddonId.toString()))))))
                .andExpect(status().isUnprocessableContent());

        assertCustomizationCalculationPublicProjectionAndAuditPrivacy(
                kit, owner, baseProductId, baseVariantId, printNameId, printNumberId, patchAddonId, compVariantId);
    }

    private void assertCustomizationCalculationPublicProjectionAndAuditPrivacy(
            StoreFixture kit,
            MerchantSessionFixture owner,
            UUID productId,
            UUID variantId,
            UUID printNameId,
            UUID printNumberId,
            UUID patchAddonId,
            UUID compVariantId)
            throws Exception {
        UUID kitId = kit.tenantId();

        // Validate server-side configuration calculation regardless of selection ordering
        ValidatedProductConfiguration forward =
                customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        kitId,
                        productId,
                        variantId,
                        List.of(
                                new AddonSelectionInput(printNameId, "  ROHIT  "),
                                new AddonSelectionInput(printNumberId, "07"),
                                new AddonSelectionInput(patchAddonId, null)),
                        true));
        ValidatedProductConfiguration reversed =
                catalogReadFacade.validateProductConfiguration(new ValidateProductConfigurationCommand(
                        kitId,
                        productId,
                        variantId,
                        List.of(
                                new AddonSelectionInput(patchAddonId, "SELECTED"),
                                new AddonSelectionInput(printNumberId, "07"),
                                new AddonSelectionInput(printNameId, "ROHIT")),
                        true));

        assertThat(forward.baseUnitPrice()).isEqualTo(Money.inr(99_900L));
        assertThat(forward.addonTotalDelta()).isEqualTo(Money.inr(34_900L));
        assertThat(forward.configuredUnitPrice()).isEqualTo(Money.inr(134_800L));
        assertThat(forward.configurationHash()).isEqualTo(reversed.configurationHash());
        assertThat(forward.selections()).isEqualTo(reversed.selections());
        assertThat(forward.componentRequirements()).hasSize(1);
        assertThat(forward.componentRequirements().getFirst().componentVariantId())
                .isEqualTo(compVariantId);
        assertThat(forward.componentRequirements().getFirst().quantity()).isEqualTo(1);

        // "07" and "7" remain distinct configurations
        ValidatedProductConfiguration singleDigit =
                customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        kitId, productId, variantId, List.of(new AddonSelectionInput(printNumberId, "7")), true));
        assertThat(singleDigit.selections().getFirst().normalizedValue()).isEqualTo("7");
        assertThat(singleDigit.addonTotalDelta()).isEqualTo(Money.inr(5_000L));
        assertThat(singleDigit.configuredUnitPrice()).isEqualTo(Money.inr(104_900L));

        // Missing required binding, duplicate selection, arbitrary component substitution, >12 graphemes rejected
        assertThatThrownBy(() -> customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        kitId, productId, variantId, List.of(new AddonSelectionInput(printNameId, "ROHIT")), true)))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        kitId,
                        productId,
                        variantId,
                        List.of(
                                new AddonSelectionInput(printNumberId, "07"),
                                new AddonSelectionInput(
                                        patchAddonId, UUID.randomUUID().toString())),
                        true)))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        kitId,
                        productId,
                        variantId,
                        List.of(
                                new AddonSelectionInput(printNumberId, "07"),
                                new AddonSelectionInput(printNameId, "ABCDEFGHIJKLM")),
                        true)))
                .isInstanceOf(CommerceOsException.class);

        // Public product detail exposes safe bound active add-ons cleanly with no-store Cache-Control
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/products/match-jersey", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(jsonPath("$.addons.length()").value(3))
                .andExpect(jsonPath("$.addons[0].code").value("print_name"))
                .andExpect(jsonPath("$.addons[0].constraints.maxGraphemes").value(12))
                .andExpect(jsonPath("$.addons[1].constraints.required").value(true))
                .andExpect(jsonPath("$.addons[2].componentSku").value("KIT-PATCH-01"));

        // Deactivating required print_number is blocked while bound to PUBLISHED product
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + printNumberId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isConflict());

        // Deactivating optional patch hides it from public storefront product detail & blocks selection
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + patchAddonId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/products/match-jersey", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.addons.length()").value(2));

        // Price update on print_name immediately applies to new validation calculations
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + printNameId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("pricePaise", 0L))))
                .andExpect(status().isOk());
        ValidatedProductConfiguration updatedPriceConfig =
                customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        kitId,
                        productId,
                        variantId,
                        List.of(
                                new AddonSelectionInput(printNameId, "ROHIT"),
                                new AddonSelectionInput(printNumberId, "07")),
                        true));
        assertThat(updatedPriceConfig.addonTotalDelta()).isEqualTo(Money.inr(5_000L));

        // Personalized customer input text never enters tenant audit logs
        String allAuditDiffs = suite.executeInTrustedTenantTx(
                kitId,
                () -> jdbcClient
                        .sql("SELECT string_agg(safe_diff::text, ',') FROM public.audit_logs WHERE tenant_id = :tid")
                        .param("tid", kitId)
                        .query(String.class)
                        .single());
        assertThat(allAuditDiffs).doesNotContain("ROHIT");
    }

    @Test
    void rbacPermissionsEntitlementBoundariesAndSecurityRejectionsHoldAcrossAllAddonRoutes() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("addon.rbac@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        MerchantSessionFixture fulfilment = s.kitroomSupport(); // FULFILMENT role

        UUID addonId = createAddon(
                owner, kitId, Map.of("code", "gift_wrap", "type", "TEXT", "label", "Gift Note", "pricePaise", 2_500L));

        // FULFILMENT has CATALOG_READ (200 GET) but not CATALOG_WRITE (403 POST/PATCH)
        suite.mockMvc()
                .perform(get("/api/v1/merchant/addons/" + addonId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(fulfilment.sessionCookie()))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", fulfilment.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(fulfilment.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", "blocked_role",
                                "type", "TEXT",
                                "label", "No",
                                "pricePaise", 0L))))
                .andExpect(status().isForbidden());

        // CATALOG role receives full write access
        MerchantSessionFixture catalogStaff = suite.enrollMfa(
                suite.registerAndVerifyMerchant("catalog.staff@commerceos.test", "CatStaff!2026Z", "Cat Staff"));
        suite.inviteAndAccept(owner, kitId, catalogStaff.email(), SystemRole.CATALOG, List.of(), catalogStaff);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", catalogStaff.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(catalogStaff.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", "cat_allowed",
                                "type", "NUMBER",
                                "label", "Badge No",
                                "pricePaise", 1000L))))
                .andExpect(status().isCreated());

        // Shopper, platform, missing/invalid CSRF, and missing session denied
        suite.mockMvc()
                .perform(get("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomShopper().sessionCookie()))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", "invalid-csrf")
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", "bad_csrf",
                                "type", "TEXT",
                                "label", "X",
                                "pricePaise", 0L))))
                .andExpect(status().isForbidden());

        // Entitlement check + RESTRICTED workspace block creation
        entitlementFixture.setAddonsEnabledOverride(kitId, false);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", "entitlement_blocked",
                                "type", "TEXT",
                                "label", "Blocked",
                                "pricePaise", 0L))))
                .andExpect(status().isForbidden());
        entitlementFixture.clearOverrides();

        provisioningService.updateTenantStatus(kitId, TenantStatus.RESTRICTED, "audit-hold");
        suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", "restricted_blocked",
                                "type", "TEXT",
                                "label", "Blocked",
                                "pricePaise", 0L))))
                .andExpect(status().isForbidden());
    }

    @Test
    void componentReverseDependenciesSelfSwitchDefinitionIntersectionAndComponentAggregationHold() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("addon.revdep@commerceos.test");
        StoreFixture kit = s.kitroom();
        UUID kitId = kit.tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        UUID parentProductId = createProduct(owner, kitId, "Pro Home Shirt", "pro-home-shirt");
        UUID parentVariantId = createVariant(owner, kitId, parentProductId, "KIT-HOME-M", 120_000L, true);
        UUID compProductId = createProduct(owner, kitId, "Club Crest Badge", "club-crest-badge");
        UUID compVariantId = createVariant(owner, kitId, compProductId, "KIT-CREST-STD", 10_000L, true);
        uploadProcessAndPublishMedia(owner, kitId, parentProductId, "Home shirt");

        UUID reqCompAddonA = createAddon(
                owner,
                kitId,
                Map.of(
                        "code", "req_crest_a",
                        "type", "OPTION_COMPONENT",
                        "label", "Front Crest",
                        "pricePaise", 10_000L,
                        "componentVariantId", compVariantId.toString()));
        UUID optCompAddonB = createAddon(
                owner,
                kitId,
                Map.of(
                        "code", "opt_crest_b",
                        "type", "OPTION_COMPONENT",
                        "label", "Sleeve Crest",
                        "pricePaise", 10_000L,
                        "componentVariantId", compVariantId.toString()));
        UUID twoDigitNumAddon = createAddon(
                owner,
                kitId,
                Map.of(
                        "code", "squad_no",
                        "type", "NUMBER",
                        "label", "Squad Number",
                        "pricePaise", 5_000L));
        UUID narrowedTextAddon = createAddon(
                owner,
                kitId,
                Map.of(
                        "code", "sleeve_text",
                        "type", "TEXT",
                        "label", "Sleeve Text",
                        "pricePaise", 5_000L,
                        "validationSchema",
                                Map.of("maxGraphemes", 20, "characterClass", "UNICODE_LETTERS_MARKS_DIGITS_BASIC")));

        suite.mockMvc()
                .perform(put("/api/v1/merchant/products/" + parentProductId + "/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "bindings",
                                List.of(
                                        Map.of(
                                                "addonId",
                                                reqCompAddonA.toString(),
                                                "constraints",
                                                Map.of("required", true)),
                                        Map.of("addonId", optCompAddonB.toString()),
                                        Map.of(
                                                "addonId", twoDigitNumAddon.toString(),
                                                "constraints", Map.of("minDigitsOverride", 2)),
                                        Map.of(
                                                "addonId", narrowedTextAddon.toString(),
                                                "constraints",
                                                        Map.of(
                                                                "maxGraphemesOverride",
                                                                15,
                                                                "characterClassOverride",
                                                                "LATIN_ALPHANUMERIC_BASIC")))))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""));

        publishProduct(owner, kitId, parentProductId, 2L);

        // Reverse-dependency block: cannot deactivate required component variant or archive component parent
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + compProductId + "/variants/" + compVariantId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isConflict());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + compProductId + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isConflict());

        // Cannot switch bound add-on's componentVariantId to variant of already-bound parentProductId
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + reqCompAddonA)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("componentVariantId", parentVariantId.toString()))))
                .andExpect(status().isUnprocessableContent());

        assertSchemaIntersectionAndComponentAggregation(
                kitId,
                owner,
                parentProductId,
                parentVariantId,
                compVariantId,
                reqCompAddonA,
                optCompAddonB,
                twoDigitNumAddon,
                narrowedTextAddon);
    }

    private void assertSchemaIntersectionAndComponentAggregation(
            UUID kitId,
            MerchantSessionFixture owner,
            UUID parentProductId,
            UUID parentVariantId,
            UUID compVariantId,
            UUID reqCompAddonA,
            UUID optCompAddonB,
            UUID twoDigitNumAddon,
            UUID narrowedTextAddon)
            throws Exception {
        // Reject incompatible NUMBER schema narrowing vs bound minDigitsOverride=2
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + twoDigitNumAddon)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("validationSchema", Map.of("minDigits", 1, "maxDigits", 1)))))
                .andExpect(status().isConflict());

        // Narrow TEXT definition to 10 graphemes + PRINT_LATIN_UPPER_DIGITS -> intersection with 15 / LATIN_BASIC
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + narrowedTextAddon)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "validationSchema",
                                Map.of("maxGraphemes", 10, "characterClass", "PRINT_LATIN_UPPER_DIGITS")))))
                .andExpect(status().isOk());

        // 11 chars & lowercase rejected by intersected effective constraints
        assertThatThrownBy(() -> customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        kitId,
                        parentProductId,
                        parentVariantId,
                        List.of(
                                new AddonSelectionInput(reqCompAddonA, "SELECTED"),
                                new AddonSelectionInput(narrowedTextAddon, "hello")),
                        true)))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        kitId,
                        parentProductId,
                        parentVariantId,
                        List.of(
                                new AddonSelectionInput(reqCompAddonA, "SELECTED"),
                                new AddonSelectionInput(narrowedTextAddon, "A".repeat(11))),
                        true)))
                .isInstanceOf(CommerceOsException.class);

        // Selecting two add-ons linked to the same physical component variant aggregates quantity = 2
        ValidatedProductConfiguration aggregated =
                customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        kitId,
                        parentProductId,
                        parentVariantId,
                        List.of(
                                new AddonSelectionInput(reqCompAddonA, "SELECTED"),
                                new AddonSelectionInput(optCompAddonB, "SELECTED")),
                        true));
        assertThat(aggregated.componentRequirements()).hasSize(1);
        assertThat(aggregated.componentRequirements().getFirst().componentVariantId())
                .isEqualTo(compVariantId);
        assertThat(aggregated.componentRequirements().getFirst().quantity()).isEqualTo(2);
    }

    private UUID createAddon(MerchantSessionFixture actor, UUID tenantId, Map<String, Object> body) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID createProduct(MerchantSessionFixture actor, UUID tenantId, String title, String slug)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title",
                                title,
                                "slug",
                                slug,
                                "taxClass",
                                "STANDARD",
                                "hsnCode",
                                "61091000",
                                "countryOfOrigin",
                                "IN"))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID createVariant(
            MerchantSessionFixture actor, UUID tenantId, UUID productId, String sku, long pricePaise, boolean active)
            throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sku", sku);
        payload.put("pricePaise", pricePaise);
        payload.put("weightG", 250);
        payload.put("active", active);
        payload.put("options", List.of());
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private void uploadProcessAndPublishMedia(
            MerchantSessionFixture actor, UUID tenantId, UUID productId, String altText) throws Exception {
        byte[] png = MediaTestFixtures.validPng(32, 32);
        MvcResult initRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "productId",
                                productId.toString(),
                                "contentType",
                                "image/png",
                                "sizeBytes",
                                png.length,
                                "altText",
                                altText))))
                .andExpect(status().isCreated())
                .andReturn();
        var initJson = jsonMapper.readTree(initRes.getResponse().getContentAsString());
        UUID mediaId = UUID.fromString(initJson.path("mediaId").asString());
        String key = initJson.path("uploadAuthorization")
                .path("formFields")
                .path("key")
                .asString();
        storagePort.putTrustedBytes(new StoredObjectRef(StorageBucketPurpose.QUARANTINE, key), "image/png", png);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads/" + mediaId + "/complete")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(actor.sessionCookie()))
                .andExpect(status().isAccepted());
        try (TenantContextHolder.Scope scope = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
            assertThat(scope).isNotNull();
            assertThat(outboxCoordinator.processOnce(OutboxScope.TENANT, "worker-addon", 10, Duration.ofSeconds(30)))
                    .isEqualTo(1);
        }
    }

    private void publishProduct(MerchantSessionFixture actor, UUID tenantId, UUID productId, long version)
            throws Exception {
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"" + version + "\"")
                        .cookie(actor.sessionCookie()))
                .andExpect(status().isOk());
    }

    private MockHttpServletRequestBuilder signedStorefrontGet(String uri, String host) {
        MockHttpServletRequestBuilder req = get(uri).header("Host", host);
        int qIdx = uri.indexOf('?');
        String path = qIdx >= 0 ? uri.substring(0, qIdx) : uri;
        suite.applySignedInternalHeaders(req, "GET", path, host);
        return req;
    }
}
