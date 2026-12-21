package com.commerceos.inventory.internal.seed;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductAddon;
import com.commerceos.catalog.application.PublicCatalogModels.PublicVariantDetail;
import com.commerceos.inventory.application.InventoryInitializationService;
import com.commerceos.inventory.domain.StockLocation;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.inventory.internal.persistence.StockLocationJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;

/**
 * Local-only idempotent inventory seeder establishing active origin locations and ledger-backed
 * stock balances for fictional demo variants across {@code kitroom} and {@code loomcraft}.
 * Strictly forbidden in {@code prod} or {@code worker} profiles.
 */
@Configuration(proxyBeanMethods = false)
@Profile("local & !prod & !worker")
@ConditionalOnProperty(prefix = "commerceos.catalog", name = "seed-demo-catalog", havingValue = "true")
public class DevDemoInventorySeeder {

    private static final Logger log = LoggerFactory.getLogger(DevDemoInventorySeeder.class);

    private static final List<String> KITROOM_PRODUCT_SLUGS = List.of(
            "aero-training-knit-top",
            "meridian-track-shell-jacket",
            "tempo-woven-movement-shorts",
            "endurance-merino-crew-pair",
            "pitch-transit-kit-duffel");

    private static final List<String> LOOMCRAFT_PRODUCT_SLUGS = List.of(
            "natural-loom-tote", "terracotta-slub-table-runner", "indigo-workshop-apron", "raw-linen-cushion-cover");

    private static final Map<String, Integer> SKU_OPENING_STOCK = Map.ofEntries(
            Map.entry("KR-ATKT-M", 12),
            Map.entry("KR-MTSJ-M", 8),
            Map.entry("KR-MTSJ-L", 0),
            Map.entry("KR-MTSJ-SLATE-M", 5),
            Map.entry("KR-TWMS-M", 14),
            Map.entry("KR-EMCP-ONE", 20),
            Map.entry("KR-PTKD-40L", 6),
            Map.entry("KR-PATCH-STD", 25),
            Map.entry("LC-NLT-18OZ", 10),
            Map.entry("LC-TSTR-180", 9),
            Map.entry("LC-TSTR-240", 0),
            Map.entry("LC-IWUA-ONE", 11),
            Map.entry("LC-RLCC-45", 15));

    private static final Set<String> OUT_OF_STOCK_SKUS = Set.of("KR-MTSJ-L", "LC-TSTR-240");

    private final TenantDirectory tenantDirectory;
    private final CatalogReadFacade catalogReadFacade;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final StockLocationJdbcRepository locationRepository;
    private final InventoryItemJdbcRepository itemRepository;
    private final InventoryInitializationService initializationService;
    private final Environment environment;
    private final Clock clock;
    private final boolean seedEnabled;

    public DevDemoInventorySeeder(
            TenantDirectory tenantDirectory,
            CatalogReadFacade catalogReadFacade,
            TenantTransactionExecutor tenantTxExecutor,
            StockLocationJdbcRepository locationRepository,
            InventoryItemJdbcRepository itemRepository,
            InventoryInitializationService initializationService,
            Environment environment,
            Clock clock,
            @Value("${commerceos.catalog.seed-demo-catalog:false}") boolean seedEnabled) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.locationRepository = Objects.requireNonNull(locationRepository, "locationRepository must not be null");
        this.itemRepository = Objects.requireNonNull(itemRepository, "itemRepository must not be null");
        this.initializationService =
                Objects.requireNonNull(initializationService, "initializationService must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.seedEnabled = seedEnabled;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE)
    public void seedDemoInventory() {
        if (Arrays.asList(environment.getActiveProfiles()).contains("prod") || !seedEnabled) {
            throw new IllegalStateException("Demo inventory seeding is forbidden in production profiles.");
        }
        tenantDirectory
                .findTenantBySlug("kitroom")
                .ifPresent(t -> seedTenantInventory(
                        t.id(),
                        "kr-blr-01",
                        "Kitroom Bengaluru Studio Warehouse (Demo)",
                        "14 Indiranagar 100 Feet Road",
                        "Bengaluru",
                        "KA",
                        "560001",
                        KITROOM_PRODUCT_SLUGS));
        tenantDirectory
                .findTenantBySlug("loomcraft")
                .ifPresent(t -> seedTenantInventory(
                        t.id(),
                        "lc-jai-01",
                        "Loomcraft Jaipur Loomery Dispatch (Demo)",
                        "22 Johari Artisan Lane",
                        "Jaipur",
                        "RJ",
                        "302001",
                        LOOMCRAFT_PRODUCT_SLUGS));
    }

    private void seedTenantInventory(
            UUID tenantId,
            String locationCode,
            String locationName,
            String addressLine1,
            String city,
            String stateCode,
            String postalCode,
            List<String> productSlugs) {
        Instant now = clock.instant();
        StockLocation activeLocation = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> locationRepository.findActive(tenantId).orElseGet(() -> {
                    StockLocation created = new StockLocation(
                            UUID.nameUUIDFromBytes(
                                    (tenantId + ":loc:" + locationCode).getBytes(StandardCharsets.UTF_8)),
                            tenantId,
                            locationCode,
                            locationName,
                            addressLine1,
                            null,
                            city,
                            stateCode,
                            postalCode,
                            "IN",
                            true,
                            1L,
                            now,
                            now);
                    locationRepository.insert(created);
                    return created;
                }));

        for (String slug : productSlugs) {
            var productOpt = catalogReadFacade.findPublicProductBySlug(tenantId, slug);
            if (productOpt.isEmpty()) {
                continue;
            }
            for (PublicVariantDetail variant : productOpt.get().variants()) {
                initializeVariantIfMissing(tenantId, variant.id(), variant.sku(), activeLocation.id());
            }
            for (PublicProductAddon addon : productOpt.get().addons()) {
                if (addon.componentVariantId() != null) {
                    initializeVariantIfMissing(
                            tenantId,
                            addon.componentVariantId(),
                            addon.componentSku() != null ? addon.componentSku() : addon.code(),
                            activeLocation.id());
                }
            }
        }
        log.info(
                "Verified local demo inventory balances for tenant [tenantId={}, locationCode={}]",
                tenantId,
                locationCode);
    }

    private void initializeVariantIfMissing(UUID tenantId, UUID variantId, String sku, UUID locationId) {
        boolean alreadyTracked = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> itemRepository.findActiveByVariant(tenantId, variantId).isPresent());
        if (alreadyTracked) {
            return;
        }
        int openingOnHand = SKU_OPENING_STOCK.getOrDefault(sku, OUT_OF_STOCK_SKUS.contains(sku) ? 0 : 10);
        initializationService.initializeAtLocation(
                tenantId,
                variantId,
                locationId,
                openingOnHand,
                2,
                ActorType.SYSTEM,
                "system:local-demo-seeder",
                "seed:init:" + variantId,
                "Local demo opening stock initialization");
    }
}
