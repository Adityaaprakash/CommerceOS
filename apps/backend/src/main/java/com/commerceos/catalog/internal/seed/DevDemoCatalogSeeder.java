package com.commerceos.catalog.internal.seed;

import com.commerceos.catalog.domain.AddonDefinition;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.AddonValidationSchema.NumberAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.TextAddonSchema;
import com.commerceos.catalog.domain.MeasurementUnit;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.catalog.domain.SizeGuide;
import com.commerceos.catalog.domain.SizeGuideMeasurements;
import com.commerceos.catalog.domain.SizeGuideMeasurements.MeasurementColumn;
import com.commerceos.catalog.domain.SizeGuideMeasurements.MeasurementRow;
import com.commerceos.catalog.domain.SizeGuideOverride;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.SizeGuideJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
 * Local-only idempotent seeder populating synthetic {@code DRAFT} catalog and size-guide fixtures
 * for the fictional {@code kitroom} and {@code loomcraft} reference tenants.
 * Never active in {@code prod} or {@code worker} profiles and never seeds {@code PUBLISHED} products
 * without Phase 3B variants/media.
 */
@Configuration(proxyBeanMethods = false)
@Profile("local & !prod & !worker")
@ConditionalOnProperty(prefix = "commerceos.catalog", name = "seed-demo-catalog", havingValue = "true")
public class DevDemoCatalogSeeder {

    private static final Logger log = LoggerFactory.getLogger(DevDemoCatalogSeeder.class);

    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final SizeGuideJdbcRepository sizeGuideRepository;
    private final ProductJdbcRepository productRepository;
    private final AddonJdbcRepository addonRepository;
    private final Environment environment;
    private final Clock clock;
    private final boolean seedEnabled;

    public DevDemoCatalogSeeder(
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            SizeGuideJdbcRepository sizeGuideRepository,
            ProductJdbcRepository productRepository,
            AddonJdbcRepository addonRepository,
            Environment environment,
            Clock clock,
            @Value("${commerceos.catalog.seed-demo-catalog:false}") boolean seedEnabled) {
        this.tenantDirectory = tenantDirectory;
        this.tenantTxExecutor = tenantTxExecutor;
        this.sizeGuideRepository = sizeGuideRepository;
        this.productRepository = productRepository;
        this.addonRepository = addonRepository;
        this.environment = environment;
        this.clock = clock;
        this.seedEnabled = seedEnabled;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE)
    public void seedDemoCatalog() {
        if (Arrays.asList(environment.getActiveProfiles()).contains("prod") || !seedEnabled) {
            throw new IllegalStateException("Demo catalog seeding is forbidden in production profiles.");
        }
        tenantDirectory.findTenantBySlug("kitroom").ifPresent(t -> seedKitroomFixtures(t.id()));
        tenantDirectory.findTenantBySlug("loomcraft").ifPresent(t -> seedLoomcraftFixtures(t.id()));
    }

    private void seedKitroomFixtures(UUID tenantId) {
        Instant now = clock.instant();
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            SizeGuide apparelGuide = sizeGuideRepository
                    .findByCode(tenantId, "apparel-standard")
                    .orElseGet(() -> {
                        SizeGuide guide = new SizeGuide(
                                UUID.randomUUID(),
                                tenantId,
                                "apparel-standard",
                                "Standard Matchday Apparel Fit",
                                MeasurementUnit.CM,
                                new SizeGuideMeasurements(
                                        List.of(
                                                new MeasurementColumn("chest", "Chest"),
                                                new MeasurementColumn("length", "Length")),
                                        List.of(
                                                new MeasurementRow(
                                                        "S",
                                                        Map.of(
                                                                "chest", new BigDecimal("94"),
                                                                "length", new BigDecimal("68"))),
                                                new MeasurementRow(
                                                        "M",
                                                        Map.of(
                                                                "chest", new BigDecimal("100"),
                                                                "length", new BigDecimal("70"))))),
                                "Athletic regular cut. Size up for relaxed layering.",
                                true,
                                1L,
                                now,
                                now);
                        sizeGuideRepository.insert(guide);
                        return guide;
                    });

            if (productRepository
                    .findBySlug(tenantId, "kitroom-home-match-jersey")
                    .isEmpty()) {
                productRepository.insert(new Product(
                        UUID.randomUUID(),
                        tenantId,
                        "Kitroom Home Matchday Jersey (Draft)",
                        "kitroom-home-match-jersey",
                        "Breathable matchday knit fabric with woven crest.",
                        ProductStatus.DRAFT,
                        ProductTaxClass.STANDARD,
                        "61091000",
                        "IN",
                        true,
                        apparelGuide.id(),
                        new SizeGuideOverride(null, null, "Slim player-issue silhouette. Consider one size larger."),
                        null,
                        1L,
                        now,
                        now));
            }
            seedDemoAddon(tenantId, "print_name", AddonType.TEXT, "Player Name Print", 15_000L, now);
            seedDemoAddon(tenantId, "print_number", AddonType.NUMBER, "Squad Number Print", 5_000L, now);
        });
        log.info("Verified local demo catalog DRAFT fixtures for kitroom [tenantId={}]", tenantId);
    }

    private void seedLoomcraftFixtures(UUID tenantId) {
        Instant now = clock.instant();
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            SizeGuide canvasGuide = sizeGuideRepository
                    .findByCode(tenantId, "canvas-carry-dimensions")
                    .orElseGet(() -> {
                        SizeGuide guide = new SizeGuide(
                                UUID.randomUUID(),
                                tenantId,
                                "canvas-carry-dimensions",
                                "Canvas Tote & Carry Dimensions",
                                MeasurementUnit.CM,
                                new SizeGuideMeasurements(
                                        List.of(
                                                new MeasurementColumn("width", "Width"),
                                                new MeasurementColumn("height", "Height"),
                                                new MeasurementColumn("gusset", "Gusset")),
                                        List.of(
                                                new MeasurementRow(
                                                        "Compact",
                                                        Map.of(
                                                                "width", new BigDecimal("32"),
                                                                "height", new BigDecimal("36"),
                                                                "gusset", new BigDecimal("10"))),
                                                new MeasurementRow(
                                                        "Weekender",
                                                        Map.of(
                                                                "width", new BigDecimal("44"),
                                                                "height", new BigDecimal("38"),
                                                                "gusset", new BigDecimal("15"))))),
                                "Hand-finished woven tolerances +/- 1 cm.",
                                true,
                                1L,
                                now,
                                now);
                        sizeGuideRepository.insert(guide);
                        return guide;
                    });

            if (productRepository
                    .findBySlug(tenantId, "loomcraft-heavyweight-canvas-tote")
                    .isEmpty()) {
                productRepository.insert(new Product(
                        UUID.randomUUID(),
                        tenantId,
                        "Loomcraft Heavyweight Canvas Tote (Draft)",
                        "loomcraft-heavyweight-canvas-tote",
                        "Unbleached 480gsm organic cotton canvas tote with reinforced handles.",
                        ProductStatus.DRAFT,
                        ProductTaxClass.STANDARD,
                        "42022220",
                        "IN",
                        false,
                        canvasGuide.id(),
                        null,
                        null,
                        1L,
                        now,
                        now));
            }
            seedDemoAddon(tenantId, "personal_message", AddonType.TEXT, "Personal Woven Note", 9_900L, now);
            seedDemoAddon(tenantId, "custom_label_number", AddonType.NUMBER, "Woven Tag Number", 0L, now);
        });
        log.info("Verified local demo catalog DRAFT fixtures for loomcraft [tenantId={}]", tenantId);
    }

    private void seedDemoAddon(UUID tenantId, String code, AddonType type, String label, long pricePaise, Instant now) {
        if (addonRepository.findByCode(tenantId, code).isPresent()) {
            return;
        }
        addonRepository.insertDefinition(new AddonDefinition(
                UUID.randomUUID(),
                tenantId,
                code,
                type,
                label,
                pricePaise,
                "INR",
                type == AddonType.TEXT ? TextAddonSchema.defaults() : NumberAddonSchema.defaults(),
                null,
                true,
                1L,
                now,
                now));
    }
}
