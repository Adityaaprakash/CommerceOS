package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.domain.ProductImageStatus;
import com.commerceos.catalog.domain.ProductPublicationReadiness.ReadinessEvidence;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.internal.media.SafeImageProcessor;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository;
import com.commerceos.catalog.internal.persistence.AttributeJdbcRepository;
import com.commerceos.catalog.internal.persistence.CategoryJdbcRepository;
import com.commerceos.catalog.internal.persistence.CollectionJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductImageJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.catalog.internal.persistence.SizeGuideJdbcRepository;
import com.commerceos.catalog.internal.readiness.RealProductPublicationReadiness;
import com.commerceos.catalog.internal.seed.DevDemoCatalogSeeder;
import com.commerceos.inventory.application.InventoryInitializationService;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockLocationJdbcRepository;
import com.commerceos.inventory.internal.seed.DevDemoInventorySeeder;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.MediaTestContainers;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.storefront.internal.config.StorefrontProperties;
import com.commerceos.storefront.internal.persistence.StorefrontJdbcRepository;
import com.commerceos.storefront.internal.seed.DevDemoStorefrontSeeder;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import com.commerceos.tenancy.internal.seed.DevDemoTenantSeeder;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Verifies production-profile exclusion, repeatability/idempotency, real MinIO derivative storage,
 * and publication readiness across local-only demo seeders ({@code DevDemoTenantSeeder},
 * {@code DevDemoStorefrontSeeder}, {@code DevDemoCatalogSeeder}).
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import(IsolationTestSupport.HarnessBeansConfig.class)
class DevDemoSeedersIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5mP8qR2k";
    private static final String MIGRATION_PW = "TestMigPw_9vK3nW6c";
    private static final String RUNTIME_PW = "TestAppPw_7bH4tZ1y";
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
    private ApplicationContext applicationContext;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private TenantDirectory tenantDirectory;

    @Autowired
    private TenancyJdbcRepository tenancyRepository;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private StorefrontJdbcRepository storefrontRepository;

    @Autowired
    private SizeGuideJdbcRepository sizeGuideRepository;

    @Autowired
    private CategoryJdbcRepository categoryRepository;

    @Autowired
    private CollectionJdbcRepository collectionRepository;

    @Autowired
    private ProductJdbcRepository productRepository;

    @Autowired
    private ProductVariantJdbcRepository variantRepository;

    @Autowired
    private ProductImageJdbcRepository imageRepository;

    @Autowired
    private AddonJdbcRepository addonRepository;

    @Autowired
    private AttributeJdbcRepository attributeRepository;

    @Autowired
    private ProductSearchRepository productSearchRepository;

    @Autowired
    private SafeImageProcessor safeImageProcessor;

    @Autowired
    private StoragePort storagePort;

    @Autowired
    private RealProductPublicationReadiness publicationReadiness;

    @Autowired
    private TenancyProperties tenancyProperties;

    @Autowired
    private StorefrontProperties storefrontProperties;

    @Autowired
    private CatalogReadFacade catalogReadFacade;

    @Autowired
    private StockLocationJdbcRepository stockLocationRepository;

    @Autowired
    private InventoryItemJdbcRepository inventoryItemRepository;

    @Autowired
    private InventoryInitializationService inventoryInitializationService;

    @Autowired
    private InventoryReadFacade inventoryReadFacade;

    @Autowired
    private Clock clock;

    @Test
    void demoSeedersAreExcludedFromTestAndProdProfiles() {
        assertThat(applicationContext.getBeansOfType(DevDemoTenantSeeder.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(DevDemoStorefrontSeeder.class))
                .isEmpty();
        assertThat(applicationContext.getBeansOfType(DevDemoCatalogSeeder.class))
                .isEmpty();
        assertThat(applicationContext.getBeansOfType(DevDemoInventorySeeder.class))
                .isEmpty();

        MockEnvironment prodEnv = new MockEnvironment().withProperty("dummy", "1");
        prodEnv.setActiveProfiles("prod");

        DevDemoTenantSeeder tenantSeeder = new DevDemoTenantSeeder(
                provisioningService, tenancyRepository, tenantTxExecutor, tenancyProperties, prodEnv, clock);
        assertThatThrownBy(tenantSeeder::seedLocalDemoTenants)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("forbidden in production");

        DevDemoStorefrontSeeder storefrontSeeder = new DevDemoStorefrontSeeder(
                tenantDirectory, tenantTxExecutor, storefrontRepository, storefrontProperties, prodEnv, clock);
        assertThatThrownBy(storefrontSeeder::seedLocalDemoStorefronts)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("forbidden in production");

        DevDemoCatalogSeeder catalogSeeder = new DevDemoCatalogSeeder(
                tenantDirectory,
                tenantTxExecutor,
                sizeGuideRepository,
                categoryRepository,
                collectionRepository,
                productRepository,
                variantRepository,
                imageRepository,
                addonRepository,
                attributeRepository,
                productSearchRepository,
                safeImageProcessor,
                storagePort,
                prodEnv,
                clock,
                true);
        assertThatThrownBy(catalogSeeder::seedDemoCatalog)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("forbidden in production");

        DevDemoInventorySeeder inventorySeeder = new DevDemoInventorySeeder(
                tenantDirectory,
                catalogReadFacade,
                tenantTxExecutor,
                stockLocationRepository,
                inventoryItemRepository,
                inventoryInitializationService,
                prodEnv,
                clock,
                true);
        assertThatThrownBy(inventorySeeder::seedDemoInventory)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("forbidden in production");
    }

    @Test
    void demoSeedersAreIdempotentPublishValidMediaAndRespectTenantIsolation() {
        MockEnvironment localEnv = new MockEnvironment();
        localEnv.setActiveProfiles("local");

        TenancyProperties enabledTenancyProps = new TenancyProperties(
                tenancyProperties.baseDomain(),
                tenancyProperties.internalHmacSecret(),
                tenancyProperties.internalControlToken(),
                tenancyProperties.internalSignatureTtl(),
                tenancyProperties.internalSignatureFutureSkew(),
                tenancyProperties.trustForwardedHost(),
                tenancyProperties.trustedProxyCidrs(),
                tenancyProperties.trustedInternalCidrs(),
                tenancyProperties.allowDirectHostResolution(),
                tenancyProperties.requireTlsActive(),
                true,
                tenancyProperties.reservedSubdomains(),
                tenancyProperties.merchantPortalOrigin(),
                tenancyProperties.staffInvitationTtl());
        StorefrontProperties enabledStorefrontProps = new StorefrontProperties(true, storefrontProperties.search());

        DevDemoTenantSeeder tenantSeeder = new DevDemoTenantSeeder(
                provisioningService, tenancyRepository, tenantTxExecutor, enabledTenancyProps, localEnv, clock);
        DevDemoStorefrontSeeder storefrontSeeder = new DevDemoStorefrontSeeder(
                tenantDirectory, tenantTxExecutor, storefrontRepository, enabledStorefrontProps, localEnv, clock);
        DevDemoCatalogSeeder catalogSeeder = new DevDemoCatalogSeeder(
                tenantDirectory,
                tenantTxExecutor,
                sizeGuideRepository,
                categoryRepository,
                collectionRepository,
                productRepository,
                variantRepository,
                imageRepository,
                addonRepository,
                attributeRepository,
                productSearchRepository,
                safeImageProcessor,
                storagePort,
                localEnv,
                clock,
                true);

        DevDemoInventorySeeder inventorySeeder = new DevDemoInventorySeeder(
                tenantDirectory,
                catalogReadFacade,
                tenantTxExecutor,
                stockLocationRepository,
                inventoryItemRepository,
                inventoryInitializationService,
                localEnv,
                clock,
                true);

        // Execute full demo seeding twice to prove strict idempotency
        tenantSeeder.seedLocalDemoTenants();
        storefrontSeeder.seedLocalDemoStorefronts();
        catalogSeeder.seedDemoCatalog();
        inventorySeeder.seedDemoInventory();

        tenantSeeder.seedLocalDemoTenants();
        storefrontSeeder.seedLocalDemoStorefronts();
        catalogSeeder.seedDemoCatalog();
        inventorySeeder.seedDemoInventory();

        UUID kitroomId =
                tenantDirectory.findTenantBySlug("kitroom").orElseThrow().id();
        UUID loomcraftId =
                tenantDirectory.findTenantBySlug("loomcraft").orElseThrow().id();

        tenantTxExecutor.executeInTenantTransactionWithoutResult(kitroomId, () -> {
            assertThat(productRepository.listKeyset(kitroomId, ProductStatus.PUBLISHED, null, null, 20))
                    .hasSize(5);
            assertThat(productRepository.findBySlug(kitroomId, "kitroom-home-match-jersey"))
                    .get()
                    .extracting(p -> p.status())
                    .isEqualTo(ProductStatus.DRAFT);
            assertThat(collectionRepository.listPublishedKeyset(kitroomId, null, null, 20))
                    .extracting(c -> c.slug())
                    .containsExactlyInAnyOrder("field-essentials", "sideline-seasonal-archive");
            assertThat(attributeRepository.findFilterableAttributesWithValues(kitroomId))
                    .extracting(a -> a.code())
                    .containsExactly("fit", "material");
            assertThat(storefrontRepository.listPublishedPageSlugsExcluding(kitroomId, "home"))
                    .containsExactlyInAnyOrder(
                            "about",
                            "privacy-policy",
                            "returns-and-refunds",
                            "seller-information",
                            "shipping-and-delivery",
                            "terms-and-conditions");

            for (var p : productRepository.listKeyset(kitroomId, ProductStatus.PUBLISHED, null, null, 20)) {
                ReadinessEvidence readiness = publicationReadiness.evaluate(kitroomId, p.id());
                assertThat(readiness.hasActiveVariant()).isTrue();
                assertThat(readiness.allActiveVariantsHaveValidNonnegativePrice())
                        .isTrue();
                assertThat(readiness.allActiveVariantsHavePositiveWeight()).isTrue();
                assertThat(readiness.hasApprovedSafeImageWithAltText()).isTrue();
                var images = imageRepository.listByProductId(kitroomId, p.id());
                assertThat(images).hasSizeGreaterThanOrEqualTo(1);
                for (var img : images) {
                    assertThat(img.status()).isEqualTo(ProductImageStatus.PUBLISHED);
                    assertThat(img.active()).isTrue();
                    byte[] stored = storagePort.readBoundedBytes(
                            new StoredObjectRef(StorageBucketPurpose.MEDIA, img.objectKey()), 1024 * 1024);
                    assertThat(stored.length).isGreaterThan(1000);
                }
            }

            assertTenantInventorySeeded(kitroomId, "kr-blr-01", "meridian-track-shell-jacket");
            assertProductAddons(kitroomId, "aero-training-knit-top", "print_name", "print_number", "sleeve_patch");
            assertProductAddons(kitroomId, "pitch-transit-kit-duffel", "bag_tag_name");
        });

        tenantTxExecutor.executeInTenantTransactionWithoutResult(loomcraftId, () -> {
            assertThat(productRepository.listKeyset(loomcraftId, ProductStatus.PUBLISHED, null, null, 20))
                    .hasSize(4);
            assertThat(productRepository.findBySlug(loomcraftId, "loomcraft-heavyweight-canvas-tote"))
                    .get()
                    .extracting(p -> p.status())
                    .isEqualTo(ProductStatus.DRAFT);
            assertThat(collectionRepository.listPublishedKeyset(loomcraftId, null, null, 20))
                    .extracting(c -> c.slug())
                    .containsExactly("natural-canvas");
            assertThat(collectionRepository.findPublishedBySlug(loomcraftId, "field-essentials"))
                    .isEmpty();
            assertThat(attributeRepository.findFilterableAttributesWithValues(loomcraftId))
                    .extracting(a -> a.code())
                    .containsExactly("craft", "finish");
            for (var p : productRepository.listKeyset(loomcraftId, ProductStatus.PUBLISHED, null, null, 20)) {
                ReadinessEvidence readiness = publicationReadiness.evaluate(loomcraftId, p.id());
                assertThat(readiness.hasActiveVariant()).isTrue();
                assertThat(readiness.allActiveVariantsHavePositiveWeight()).isTrue();
                assertThat(readiness.hasApprovedSafeImageWithAltText()).isTrue();
                var images = imageRepository.listByProductId(loomcraftId, p.id());
                assertThat(images).hasSizeGreaterThanOrEqualTo(1);
                for (var img : images) {
                    assertThat(img.status()).isEqualTo(ProductImageStatus.PUBLISHED);
                    byte[] stored = storagePort.readBoundedBytes(
                            new StoredObjectRef(StorageBucketPurpose.MEDIA, img.objectKey()), 1024 * 1024);
                    assertThat(stored.length).isGreaterThan(1000);
                }
            }

            assertTenantInventorySeeded(loomcraftId, "lc-jai-01", "terracotta-slub-table-runner");
            assertProductAddons(loomcraftId, "natural-loom-tote", "personal_message", "custom_label_number");
        });
    }

    private void assertProductAddons(UUID tenantId, String slug, String... expectedCodes) {
        assertThat(catalogReadFacade
                        .findPublicProductBySlug(tenantId, slug)
                        .orElseThrow()
                        .addons())
                .extracting(a -> a.code())
                .containsExactly(expectedCodes);
    }

    private void assertTenantInventorySeeded(UUID tenantId, String expectedLocationCode, String multiVariantSlug) {
        assertThat(inventoryReadFacade.findActiveStockLocation(tenantId))
                .isPresent()
                .get()
                .extracting(loc -> loc.code())
                .isEqualTo(expectedLocationCode);
        assertThat(inventoryReadFacade.reconcileTenantInventory(tenantId).balanced())
                .isTrue();
        var product = catalogReadFacade
                .findPublicProductBySlug(tenantId, multiVariantSlug)
                .orElseThrow();
        assertThat(product.variants()).allMatch(v -> !v.options().isEmpty());
        assertThat(product.images()).anyMatch(img -> img.variantId() != null);
        var stock = inventoryReadFacade.findActiveInventoryByVariantIds(
                tenantId, product.variants().stream().map(v -> v.id()).toList());
        var bySku = new java.util.LinkedHashMap<String, Integer>();
        for (var v : product.variants()) {
            bySku.put(v.sku(), stock.get(v.id()).available());
        }
        assertThat(bySku.values()).anyMatch(avail -> avail > 0);
        assertThat(bySku.values()).anyMatch(avail -> avail == 0);
    }
}
