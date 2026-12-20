package com.commerceos.catalog.internal.seed;

import com.commerceos.catalog.domain.AddonDefinition;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.AddonValidationSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.ComponentAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.NumberAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.TextAddonSchema;
import com.commerceos.catalog.domain.AttributeDefinition;
import com.commerceos.catalog.domain.AttributeType;
import com.commerceos.catalog.domain.AttributeValue;
import com.commerceos.catalog.domain.CatalogCollection;
import com.commerceos.catalog.domain.Category;
import com.commerceos.catalog.domain.CollectionStatus;
import com.commerceos.catalog.domain.MeasurementUnit;
import com.commerceos.catalog.domain.MediaInputPolicy;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductAddonBinding;
import com.commerceos.catalog.domain.ProductAddonConstraints;
import com.commerceos.catalog.domain.ProductImage;
import com.commerceos.catalog.domain.ProductImageStatus;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.domain.SizeGuide;
import com.commerceos.catalog.domain.SizeGuideMeasurements;
import com.commerceos.catalog.domain.SizeGuideMeasurements.MeasurementColumn;
import com.commerceos.catalog.domain.SizeGuideMeasurements.MeasurementRow;
import com.commerceos.catalog.domain.SizeGuideOverride;
import com.commerceos.catalog.domain.TextCharacterClass;
import com.commerceos.catalog.domain.VariantInputPolicy;
import com.commerceos.catalog.domain.VariantInputPolicy.OptionSelectionPair;
import com.commerceos.catalog.internal.media.SafeImageProcessor;
import com.commerceos.catalog.internal.media.SafeImageProcessor.SanitizedDerivative;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository;
import com.commerceos.catalog.internal.persistence.AttributeJdbcRepository;
import com.commerceos.catalog.internal.persistence.AttributeJdbcRepository.ProductAttributeValueLink;
import com.commerceos.catalog.internal.persistence.CategoryJdbcRepository;
import com.commerceos.catalog.internal.persistence.CollectionJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductImageJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.catalog.internal.persistence.SizeGuideJdbcRepository;
import com.commerceos.catalog.internal.seed.DemoStudioImageRenderer.Motif;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoragePort.StorageUnavailableException;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.awt.Color;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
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
 * Local-only idempotent seeder populating representative catalog records (DRAFT fixtures plus
 * published categories, collections, products, variants, and SafeImageProcessor-sanitized MinIO
 * derivatives) for the fictional {@code kitroom} and {@code loomcraft} reference tenants.
 * Strictly forbidden in {@code prod} or {@code worker} profiles.
 */
@Configuration(proxyBeanMethods = false)
@Profile("local & !prod & !worker")
@ConditionalOnProperty(prefix = "commerceos.catalog", name = "seed-demo-catalog", havingValue = "true")
public class DevDemoCatalogSeeder {

    private static final Logger log = LoggerFactory.getLogger(DevDemoCatalogSeeder.class);
    private static final HexFormat HEX = HexFormat.of();

    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final SizeGuideJdbcRepository sizeGuideRepository;
    private final CategoryJdbcRepository categoryRepository;
    private final CollectionJdbcRepository collectionRepository;
    private final ProductJdbcRepository productRepository;
    private final ProductVariantJdbcRepository variantRepository;
    private final ProductImageJdbcRepository imageRepository;
    private final AddonJdbcRepository addonRepository;
    private final AttributeJdbcRepository attributeRepository;
    private final ProductSearchRepository productSearchRepository;
    private final SafeImageProcessor safeImageProcessor;
    private final StoragePort storagePort;
    private final Environment environment;
    private final Clock clock;
    private final boolean seedEnabled;

    public DevDemoCatalogSeeder(
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            SizeGuideJdbcRepository sizeGuideRepository,
            CategoryJdbcRepository categoryRepository,
            CollectionJdbcRepository collectionRepository,
            ProductJdbcRepository productRepository,
            ProductVariantJdbcRepository variantRepository,
            ProductImageJdbcRepository imageRepository,
            AddonJdbcRepository addonRepository,
            AttributeJdbcRepository attributeRepository,
            ProductSearchRepository productSearchRepository,
            SafeImageProcessor safeImageProcessor,
            StoragePort storagePort,
            Environment environment,
            Clock clock,
            @Value("${commerceos.catalog.seed-demo-catalog:false}") boolean seedEnabled) {
        this.tenantDirectory = tenantDirectory;
        this.tenantTxExecutor = tenantTxExecutor;
        this.sizeGuideRepository = sizeGuideRepository;
        this.categoryRepository = categoryRepository;
        this.collectionRepository = collectionRepository;
        this.productRepository = productRepository;
        this.variantRepository = variantRepository;
        this.imageRepository = imageRepository;
        this.addonRepository = addonRepository;
        this.attributeRepository = attributeRepository;
        this.productSearchRepository = productSearchRepository;
        this.safeImageProcessor = safeImageProcessor;
        this.storagePort = storagePort;
        this.environment = environment;
        this.clock = clock;
        this.seedEnabled = seedEnabled;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE - 10)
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

            Product draftJersey = productRepository
                    .findBySlug(tenantId, "kitroom-home-match-jersey")
                    .orElseGet(() -> {
                        Product created = new Product(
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
                                new SizeGuideOverride(
                                        null, null, "Slim player-issue silhouette. Consider one size larger."),
                                null,
                                1L,
                                now,
                                now);
                        productRepository.insert(created);
                        return created;
                    });

            seedDemoAddon(tenantId, "print_name", AddonType.TEXT, "Player Name Print", 15_000L, now);
            seedDemoAddon(tenantId, "print_number", AddonType.NUMBER, "Squad Number Print", 5_000L, now);

            seedKitroomPublishedCatalog(tenantId, apparelGuide.id(), draftJersey.id(), now);
            ensureKitroomProductAddonBindings(tenantId, now);
        });
        log.info("Verified local demo catalog fixtures and MinIO derivatives for kitroom [tenantId={}]", tenantId);
    }

    private void seedKitroomPublishedCatalog(UUID tenantId, UUID apparelGuideId, UUID draftJerseyId, Instant now) {
        Category apparelCat = ensureCategory(tenantId, "training-apparel", "Apparel", 1, now);
        Category outerwearCat = ensureCategory(tenantId, "outerwear", "Outerwear", 2, now);
        Category accessoriesCat = ensureCategory(tenantId, "accessories", "Accessories", 3, now);

        Map<String, AttributeSeedGroup> attrs = seedKitroomFilterableAttributes(tenantId, now);
        AttributeSeedGroup fitAttr = attrs.get("fit");
        AttributeSeedGroup materialAttr = attrs.get("material");
        AttributeSeedGroup shellColorAxis = ensureVariantAxisAttribute(
                tenantId,
                "shell_color",
                "Color",
                List.of(new AttributeValueSeed("obsidian", "Obsidian", 1), new AttributeValueSeed("slate", "Slate", 2)),
                now);
        AttributeSeedGroup garmentSizeAxis = ensureVariantAxisAttribute(
                tenantId,
                "garment_size",
                "Size",
                List.of(new AttributeValueSeed("m", "M", 1), new AttributeValueSeed("l", "L", 2)),
                now);

        Color kitBackdrop = new Color(0xF3, 0xF2, 0xEE);
        List<UUID> fieldCollectionProductIds = new ArrayList<>();

        UUID aeroId = ensurePublishedProduct(
                tenantId,
                "aero-training-knit-top",
                "Aero Training Knit Top",
                "Lightweight breathable jersey-knit training layer engineered for field sessions.",
                "61091000",
                true,
                apparelGuideId,
                apparelCat.id(),
                List.of(new DemoVariantSeed("KR-ATKT-M", "SIZE:M", 199_900L, 249_900L, 240)),
                List.of(
                        new DemoImageSeed(
                                Motif.KNIT_TOP,
                                new Color(0x1E, 0x24, 0x2B),
                                new Color(0xD4, 0xAF, 0x37),
                                kitBackdrop,
                                "Aero Training Knit Top flat studio preview"),
                        new DemoImageSeed(
                                Motif.KNIT_TOP,
                                new Color(0x2B, 0x33, 0x3C),
                                new Color(0xE8, 0xC8, 0x5A),
                                new Color(0xEB, 0xE9, 0xE2),
                                "Aero Training Knit Top neckline and trim detail")),
                now);
        ensureProductAttributeLinks(
                tenantId, aeroId, List.of(fitAttr.link("athletic"), materialAttr.link("technical_knit")), now);
        fieldCollectionProductIds.add(aeroId);

        UUID shellId = ensurePublishedProduct(
                tenantId,
                "meridian-track-shell-jacket",
                "Meridian Track Shell Jacket",
                "Wind-resistant woven outer layer with storm-zip front and articulated cuffs.",
                "62019300",
                false,
                apparelGuideId,
                outerwearCat.id(),
                List.of(
                        new DemoVariantSeed(
                                "KR-MTSJ-M",
                                "SIZE:M",
                                329_900L,
                                null,
                                480,
                                List.of(shellColorAxis.optionPair("obsidian"), garmentSizeAxis.optionPair("m"))),
                        new DemoVariantSeed(
                                "KR-MTSJ-L",
                                "SIZE:L",
                                369_900L,
                                null,
                                510,
                                List.of(shellColorAxis.optionPair("obsidian"), garmentSizeAxis.optionPair("l"))),
                        new DemoVariantSeed(
                                "KR-MTSJ-SLATE-M",
                                "COLOR:SLATE|SIZE:M",
                                349_900L,
                                399_900L,
                                480,
                                List.of(shellColorAxis.optionPair("slate"), garmentSizeAxis.optionPair("m")))),
                List.of(
                        new DemoImageSeed(
                                Motif.TRACK_SHELL,
                                new Color(0x3D, 0x4A, 0x59),
                                new Color(0xE8, 0xE6, 0xE1),
                                kitBackdrop,
                                "Meridian Track Shell Jacket Obsidian studio view"),
                        new DemoImageSeed(
                                Motif.TRACK_SHELL,
                                new Color(0x2E, 0x39, 0x46),
                                new Color(0xD4, 0xAF, 0x37),
                                new Color(0xEC, 0xEA, 0xE4),
                                "Meridian Track Shell Jacket Obsidian collar and storm-zip detail"),
                        new DemoImageSeed(
                                Motif.TRACK_SHELL,
                                new Color(0x2A, 0x34, 0x40),
                                new Color(0xC9, 0xA9, 0x42),
                                new Color(0xE6, 0xE3, 0xDA),
                                "Meridian Track Shell Jacket Obsidian M articulated cuff detail",
                                "KR-MTSJ-M"),
                        new DemoImageSeed(
                                Motif.TRACK_SHELL,
                                new Color(0x64, 0x74, 0x8B),
                                new Color(0xF1, 0xF5, 0xF9),
                                new Color(0xEA, 0xEE, 0xF2),
                                "Meridian Track Shell Jacket Slate studio view",
                                "KR-MTSJ-SLATE-M")),
                now);
        ensureProductAttributeLinks(
                tenantId, shellId, List.of(fitAttr.link("regular"), materialAttr.link("ripstop_woven")), now);
        fieldCollectionProductIds.add(shellId);

        UUID shortsId = ensurePublishedProduct(
                tenantId,
                "tempo-woven-movement-shorts",
                "Tempo Woven Movement Shorts",
                "Four-way stretch woven training shorts with reinforced pocket seams.",
                "62034300",
                true,
                apparelGuideId,
                apparelCat.id(),
                List.of(new DemoVariantSeed("KR-TWMS-M", "SIZE:M", 149_900L, null, 210)),
                new DemoImageSeed(
                        Motif.MOVEMENT_SHORTS,
                        new Color(0x28, 0x31, 0x3B),
                        new Color(0xB8, 0x9F, 0x7A),
                        kitBackdrop,
                        "Tempo Woven Movement Shorts studio preview"),
                now);
        ensureProductAttributeLinks(
                tenantId, shortsId, List.of(fitAttr.link("athletic"), materialAttr.link("ripstop_woven")), now);
        fieldCollectionProductIds.add(shortsId);

        seedKitroomAccessories(
                tenantId, accessoriesCat.id(), fitAttr, materialAttr, kitBackdrop, fieldCollectionProductIds, now);
        seedKitroomCollections(tenantId, fieldCollectionProductIds, draftJerseyId, now);
    }

    private void seedKitroomAccessories(
            UUID tenantId,
            UUID accessoriesCategoryId,
            AttributeSeedGroup fitAttr,
            AttributeSeedGroup materialAttr,
            Color kitBackdrop,
            List<UUID> fieldCollectionProductIds,
            Instant now) {
        UUID socksId = ensurePublishedProduct(
                tenantId,
                "endurance-merino-crew-pair",
                "Endurance Merino Crew Pair",
                "Cushioned merino-blend training crew socks built for repeat field wear.",
                "61159600",
                true,
                null,
                accessoriesCategoryId,
                List.of(new DemoVariantSeed("KR-EMCP-ONE", "SIZE:REGULAR", 69_900L, null, 110)),
                new DemoImageSeed(
                        Motif.CREW_SOCKS,
                        new Color(0x4A, 0x52, 0x5A),
                        new Color(0xC2, 0x5B, 0x3F),
                        kitBackdrop,
                        "Endurance Merino Crew Pair studio view"),
                now);
        ensureProductAttributeLinks(
                tenantId, socksId, List.of(fitAttr.link("regular"), materialAttr.link("merino_blend")), now);
        fieldCollectionProductIds.add(socksId);

        UUID duffelId = ensurePublishedProduct(
                tenantId,
                "pitch-transit-kit-duffel",
                "Pitch Transit Kit Duffel",
                "Structured ripstop kit bag with separated boot compartment and webbing handles.",
                "42029200",
                true,
                null,
                accessoriesCategoryId,
                List.of(new DemoVariantSeed("KR-PTKD-40L", "CAPACITY:40L", 289_900L, 329_900L, 680)),
                new DemoImageSeed(
                        Motif.KIT_DUFFEL,
                        new Color(0x22, 0x26, 0x2B),
                        new Color(0x9E, 0x8A, 0x67),
                        kitBackdrop,
                        "Pitch Transit Kit Duffel studio preview"),
                now);
        ensureProductAttributeLinks(
                tenantId, duffelId, List.of(fitAttr.link("structured"), materialAttr.link("ripstop_woven")), now);
        fieldCollectionProductIds.add(duffelId);
    }

    private void seedKitroomCollections(
            UUID tenantId, List<UUID> fieldCollectionProductIds, UUID draftJerseyId, Instant now) {
        ensureCollection(
                tenantId,
                "field-essentials",
                "Field Essentials",
                "Technical outerwear, knitwear, and matchday accessories engineered for outdoor training.",
                CollectionStatus.PUBLISHED,
                fieldCollectionProductIds,
                now);
        ensureCollection(
                tenantId,
                "sideline-seasonal-archive",
                "Sideline Seasonal Archive",
                "Published seasonal archive awaiting restock allocation.",
                CollectionStatus.PUBLISHED,
                List.of(),
                now);
        ensureCollection(
                tenantId,
                "unreleased-tunnel-pack",
                "Unreleased Tunnel Pack (Draft)",
                "Unpublished internal collection fixture.",
                CollectionStatus.DRAFT,
                List.of(draftJerseyId),
                now);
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

            Product draftTote = productRepository
                    .findBySlug(tenantId, "loomcraft-heavyweight-canvas-tote")
                    .orElseGet(() -> {
                        Product created = new Product(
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
                                now);
                        productRepository.insert(created);
                        return created;
                    });

            seedDemoAddon(tenantId, "personal_message", AddonType.TEXT, "Personal Woven Note", 9_900L, now);
            seedDemoAddon(tenantId, "custom_label_number", AddonType.NUMBER, "Woven Tag Number", 0L, now);

            seedLoomcraftPublishedCatalog(tenantId, canvasGuide.id(), draftTote.id(), now);
            ensureLoomcraftProductAddonBindings(tenantId, now);
        });
        log.info("Verified local demo catalog fixtures and MinIO derivatives for loomcraft [tenantId={}]", tenantId);
    }

    private void seedLoomcraftPublishedCatalog(UUID tenantId, UUID canvasGuideId, UUID draftToteId, Instant now) {
        Category carryCat = ensureCategory(tenantId, "carry-goods", "Carry Goods", 1, now);
        Category textilesCat = ensureCategory(tenantId, "home-textiles", "Home Textiles", 2, now);

        AttributeSeedGroup craftAttr = ensureSelectAttribute(
                tenantId,
                "craft",
                "Craft",
                List.of(
                        new AttributeValueSeed("hand_loomed", "Hand Loomed", 1),
                        new AttributeValueSeed("stonewashed", "Stonewashed", 2),
                        new AttributeValueSeed("yarn_dyed", "Yarn Dyed", 3)),
                now);
        AttributeSeedGroup finishAttr = ensureSelectAttribute(
                tenantId,
                "finish",
                "Finish",
                List.of(
                        new AttributeValueSeed("raw_canvas", "Raw Canvas", 1),
                        new AttributeValueSeed("slub_weave", "Slub Weave", 2),
                        new AttributeValueSeed("textured_linen", "Textured Linen", 3)),
                now);
        AttributeSeedGroup lengthAxis = ensureVariantAxisAttribute(
                tenantId,
                "runner_length",
                "Length",
                List.of(new AttributeValueSeed("180cm", "180 cm", 1), new AttributeValueSeed("240cm", "240 cm", 2)),
                now);

        Color loomBackdrop = new Color(0xF5, 0xF1, 0xEA);
        List<UUID> naturalCanvasIds = new ArrayList<>();

        UUID toteId = ensurePublishedProduct(
                tenantId,
                "natural-loom-tote",
                "18oz Natural Loom Tote",
                "Unbleached heavyweight organic cotton canvas carryall with reinforced webbing base.",
                "42022220",
                true,
                canvasGuideId,
                carryCat.id(),
                List.of(new DemoVariantSeed("LC-NLT-18OZ", "SIZE:STANDARD", 165_000L, 195_000L, 520)),
                List.of(
                        new DemoImageSeed(
                                Motif.CANVAS_TOTE,
                                new Color(0xD8, 0xCE, 0xBE),
                                new Color(0x0F, 0x4C, 0x5C),
                                loomBackdrop,
                                "18oz Natural Loom Tote studio view"),
                        new DemoImageSeed(
                                Motif.CANVAS_TOTE,
                                new Color(0xC9, 0xBE, 0xAB),
                                new Color(0x16, 0x5E, 0x70),
                                new Color(0xEC, 0xE6, 0xDC),
                                "18oz Natural Loom Tote webbing handle and base detail")),
                now);
        ensureProductAttributeLinks(
                tenantId, toteId, List.of(craftAttr.link("hand_loomed"), finishAttr.link("raw_canvas")), now);
        naturalCanvasIds.add(toteId);

        UUID runnerId = ensurePublishedProduct(
                tenantId,
                "terracotta-slub-table-runner",
                "Terracotta Slub Woven Table Runner",
                "Hand-loomed slub cotton dining table runner finished with raw selvedge ends.",
                "63025100",
                true,
                null,
                textilesCat.id(),
                List.of(
                        new DemoVariantSeed(
                                "LC-TSTR-180",
                                "LENGTH:180CM",
                                129_900L,
                                null,
                                410,
                                List.of(lengthAxis.optionPair("180cm"))),
                        new DemoVariantSeed(
                                "LC-TSTR-240",
                                "LENGTH:240CM",
                                159_900L,
                                null,
                                520,
                                List.of(lengthAxis.optionPair("240cm")))),
                List.of(
                        new DemoImageSeed(
                                Motif.TABLE_RUNNER,
                                new Color(0xA4, 0x5D, 0x46),
                                new Color(0xE9, 0xDF, 0xCE),
                                loomBackdrop,
                                "Terracotta Slub Woven Table Runner folded view"),
                        new DemoImageSeed(
                                Motif.TABLE_RUNNER,
                                new Color(0x8E, 0x4D, 0x39),
                                new Color(0xDC, 0xCE, 0xB8),
                                new Color(0xEF, 0xE8, 0xDC),
                                "Terracotta Slub Woven Table Runner 240 cm extended drape preview",
                                "LC-TSTR-240")),
                now);
        ensureProductAttributeLinks(
                tenantId, runnerId, List.of(craftAttr.link("hand_loomed"), finishAttr.link("slub_weave")), now);
        naturalCanvasIds.add(runnerId);

        UUID apronId = ensurePublishedProduct(
                tenantId,
                "indigo-workshop-apron",
                "Indigo Stonewashed Utility Apron",
                "Cross-back washed canvas studio apron with twin chest pockets and brass rivets.",
                "62114290",
                true,
                null,
                carryCat.id(),
                List.of(new DemoVariantSeed("LC-IWUA-ONE", "FIT:UNIVERSAL", 185_000L, null, 390)),
                new DemoImageSeed(
                        Motif.UTILITY_APRON,
                        new Color(0x28, 0x46, 0x5A),
                        new Color(0xC8, 0xB8, 0x9E),
                        loomBackdrop,
                        "Indigo Stonewashed Utility Apron studio view"),
                now);
        ensureProductAttributeLinks(
                tenantId, apronId, List.of(craftAttr.link("stonewashed"), finishAttr.link("raw_canvas")), now);
        naturalCanvasIds.add(apronId);

        UUID cushionId = ensurePublishedProduct(
                tenantId,
                "raw-linen-cushion-cover",
                "Raw Linen Textured Cushion Cover",
                "Heavy yarn-dyed linen cushion cover with concealed wood-button closure.",
                "63049299",
                true,
                null,
                textilesCat.id(),
                List.of(new DemoVariantSeed("LC-RLCC-45", "SIZE:45X45", 95_000L, null, 260)),
                new DemoImageSeed(
                        Motif.LINEN_CUSHION,
                        new Color(0xC7, 0xBA, 0xA6),
                        new Color(0x5B, 0x6D, 0x67),
                        loomBackdrop,
                        "Raw Linen Textured Cushion Cover preview"),
                now);
        ensureProductAttributeLinks(
                tenantId, cushionId, List.of(craftAttr.link("yarn_dyed"), finishAttr.link("textured_linen")), now);
        naturalCanvasIds.add(cushionId);

        seedLoomcraftCollections(tenantId, naturalCanvasIds, draftToteId, now);
    }

    private void seedLoomcraftCollections(UUID tenantId, List<UUID> naturalCanvasIds, UUID draftToteId, Instant now) {
        ensureCollection(
                tenantId,
                "natural-canvas",
                "Natural Canvas Carry",
                "Heavyweight loom-woven utility bags, table linens, and studio textiles.",
                CollectionStatus.PUBLISHED,
                naturalCanvasIds,
                now);
        ensureCollection(
                tenantId,
                "atelier-seasonal-draft",
                "Atelier Seasonal Draft",
                "Unpublished textile draft collection.",
                CollectionStatus.DRAFT,
                List.of(draftToteId),
                now);
    }

    private Category ensureCategory(UUID tenantId, String slug, String title, int sortOrder, Instant now) {
        return categoryRepository.findBySlug(tenantId, slug).orElseGet(() -> {
            UUID id = deterministicId(tenantId, "category:" + slug);
            Category category = new Category(id, tenantId, null, slug, title, sortOrder, true, 1L, now, now);
            categoryRepository.insert(category);
            return category;
        });
    }

    private UUID ensurePublishedProduct(
            UUID tenantId,
            String slug,
            String title,
            String description,
            String hsnCode,
            boolean codAllowed,
            UUID sizeGuideId,
            UUID categoryId,
            List<DemoVariantSeed> variantSeeds,
            DemoImageSeed imageSeed,
            Instant now) {
        return ensurePublishedProduct(
                tenantId,
                slug,
                title,
                description,
                hsnCode,
                codAllowed,
                sizeGuideId,
                categoryId,
                variantSeeds,
                List.of(imageSeed),
                now);
    }

    private UUID ensurePublishedProduct(
            UUID tenantId,
            String slug,
            String title,
            String description,
            String hsnCode,
            boolean codAllowed,
            UUID sizeGuideId,
            UUID categoryId,
            List<DemoVariantSeed> variantSeeds,
            List<DemoImageSeed> imageSeeds,
            Instant now) {
        Product product = productRepository.findBySlug(tenantId, slug).orElseGet(() -> {
            UUID productId = deterministicId(tenantId, "product:" + slug);
            Product created = new Product(
                    productId,
                    tenantId,
                    title,
                    slug,
                    description,
                    ProductStatus.PUBLISHED,
                    ProductTaxClass.STANDARD,
                    hsnCode,
                    "IN",
                    codAllowed,
                    sizeGuideId,
                    null,
                    now,
                    1L,
                    now,
                    now);
            productRepository.insert(created);
            return created;
        });

        ensureProductVariants(tenantId, product.id(), slug, variantSeeds, now);

        if (categoryRepository.findProductCategories(tenantId, product.id()).isEmpty()) {
            categoryRepository.replaceProductCategories(tenantId, product.id(), List.of(categoryId), now);
        }

        ensureVerifiedStudioImages(tenantId, product.id(), slug, imageSeeds, now);
        return product.id();
    }

    private void ensureProductVariants(
            UUID tenantId, UUID productId, String slug, List<DemoVariantSeed> variantSeeds, Instant now) {
        List<ProductVariant> existing = variantRepository.listByProductId(tenantId, productId);
        Map<String, ProductVariant> existingBySku = new LinkedHashMap<>();
        for (ProductVariant variant : existing) {
            existingBySku.put(variant.sku(), variant);
        }

        boolean changed = false;
        for (DemoVariantSeed vs : variantSeeds) {
            List<OptionSelectionPair> pairs = vs.options();
            String resolvedSignature = resolveSeedOptionSignature(vs, pairs);
            ProductVariant matched = existingBySku.get(vs.sku());
            if (matched == null) {
                UUID variantId = deterministicId(tenantId, "variant:" + slug + ":" + vs.sku());
                variantRepository.insertVariant(new ProductVariant(
                        variantId,
                        tenantId,
                        productId,
                        vs.sku(),
                        resolvedSignature,
                        vs.pricePaise(),
                        vs.compareAtPaise(),
                        Money.INR,
                        true,
                        vs.weightG(),
                        null,
                        List.of(),
                        1L,
                        now,
                        now));
                if (!pairs.isEmpty()) {
                    variantRepository.replaceVariantOptionSelections(tenantId, variantId, pairs, now);
                }
                changed = true;
            } else if (!pairs.isEmpty() && matched.selectedOptions().isEmpty()) {
                ProductVariant updated = new ProductVariant(
                        matched.id(),
                        matched.tenantId(),
                        matched.productId(),
                        matched.sku(),
                        resolvedSignature,
                        vs.pricePaise(),
                        vs.compareAtPaise(),
                        matched.currency(),
                        matched.active(),
                        vs.weightG(),
                        matched.dimensions(),
                        matched.selectedOptions(),
                        matched.version() + 1,
                        matched.createdAt(),
                        now);
                variantRepository.updateWithVersion(updated, matched.version());
                variantRepository.replaceVariantOptionSelections(tenantId, matched.id(), pairs, now);
                changed = true;
            }
        }
        if (changed) {
            productSearchRepository.refreshProductSearchVector(tenantId, productId);
        }
    }

    private static String resolveSeedOptionSignature(DemoVariantSeed vs, List<OptionSelectionPair> pairs) {
        if (pairs == null || pairs.isEmpty()) {
            return vs.optionSignature();
        }
        List<FieldViolation> violations = new ArrayList<>();
        String canonical = VariantInputPolicy.computeCanonicalOptionSignature(pairs, "/options", violations);
        if (!violations.isEmpty()) {
            throw new IllegalStateException("Invalid seeded option selections for SKU " + vs.sku());
        }
        return canonical;
    }

    private void ensureVerifiedStudioImages(
            UUID tenantId, UUID productId, String productSlug, List<DemoImageSeed> imageSeeds, Instant now) {
        List<ProductImage> existing = imageRepository.listByProductId(tenantId, productId);
        Map<UUID, ProductImage> existingById = new LinkedHashMap<>();
        for (ProductImage img : existing) {
            existingById.put(img.id(), img);
        }
        Map<String, UUID> variantIdBySku = new LinkedHashMap<>();
        for (ProductVariant variant : variantRepository.listByProductId(tenantId, productId)) {
            variantIdBySku.put(variant.sku(), variant.id());
        }

        for (int sortOrder = 0; sortOrder < imageSeeds.size(); sortOrder++) {
            ensureSingleStudioImage(
                    tenantId,
                    productId,
                    productSlug,
                    sortOrder,
                    imageSeeds.get(sortOrder),
                    existing,
                    existingById,
                    variantIdBySku,
                    now);
        }
    }

    private void ensureSingleStudioImage(
            UUID tenantId,
            UUID productId,
            String productSlug,
            int sortOrder,
            DemoImageSeed imageSeed,
            List<ProductImage> existing,
            Map<UUID, ProductImage> existingById,
            Map<String, UUID> variantIdBySku,
            Instant now) {
        String saltSuffix = imageSeed.variantSku() != null
                ? ":variant:" + imageSeed.variantSku()
                : (sortOrder == 0 ? "" : ":angle:" + sortOrder);
        UUID mediaId = deterministicId(tenantId, "media:" + productSlug + saltSuffix);
        UUID variantId = imageSeed.variantSku() == null ? null : variantIdBySku.get(imageSeed.variantSku());

        ProductImage matched = resolveMatchedStudioImage(mediaId, sortOrder, imageSeed, existing, existingById);
        if (matched != null) {
            if (matched.objectKey() != null) {
                ensureStorageObjectPresent(tenantId, productId, matched.id(), matched.objectKey(), imageSeed);
            }
            return;
        }

        byte[] rawJpeg = DemoStudioImageRenderer.renderStudioJpeg(
                imageSeed.motif(), imageSeed.primaryTone(), imageSeed.secondaryTone(), imageSeed.backdropTop());
        SanitizedDerivative derivative = safeImageProcessor.validateAndSanitize(rawJpeg, "image/jpeg");

        UUID uploadId = deterministicId(tenantId, "upload:" + productSlug + saltSuffix);
        UUID derivativeId = deterministicId(tenantId, "derivative:" + productSlug + saltSuffix);
        String objectKey =
                MediaInputPolicy.derivativeKey(tenantId, productId, mediaId, derivativeId, derivative.fileExtension());
        String quarantineKey = MediaInputPolicy.quarantineKey(tenantId, mediaId, uploadId);

        putDerivativeToStorageIfPossible(
                new StoredObjectRef(StorageBucketPurpose.MEDIA, objectKey),
                derivative.contentType(),
                derivative.bytes());

        imageRepository.insert(new ProductImage(
                mediaId,
                tenantId,
                productId,
                variantId,
                uploadId,
                objectKey,
                quarantineKey,
                null,
                imageSeed.altText(),
                sortOrder,
                ProductImageStatus.PUBLISHED,
                true,
                "image/jpeg",
                (long) rawJpeg.length,
                now,
                now,
                derivative.contentType(),
                (long) derivative.bytes().length,
                derivative.sha256Hex(),
                sha256Hex(rawJpeg),
                derivative.width(),
                derivative.height(),
                null,
                null,
                null,
                1L,
                now,
                now));
    }

    private static ProductImage resolveMatchedStudioImage(
            UUID mediaId,
            int sortOrder,
            DemoImageSeed imageSeed,
            List<ProductImage> existing,
            Map<UUID, ProductImage> existingById) {
        ProductImage matched = existingById.get(mediaId);
        if (matched == null && sortOrder == 0 && imageSeed.variantSku() == null && !existing.isEmpty()) {
            return existing.getFirst();
        }
        return matched;
    }

    private void ensureStorageObjectPresent(
            UUID tenantId, UUID productId, UUID mediaId, String objectKey, DemoImageSeed imageSeed) {
        StoredObjectRef ref = new StoredObjectRef(StorageBucketPurpose.MEDIA, objectKey);
        try {
            if (storagePort.headObject(ref).isEmpty()) {
                byte[] rawJpeg = DemoStudioImageRenderer.renderStudioJpeg(
                        imageSeed.motif(), imageSeed.primaryTone(), imageSeed.secondaryTone(), imageSeed.backdropTop());
                SanitizedDerivative derivative = safeImageProcessor.validateAndSanitize(rawJpeg, "image/jpeg");
                storagePort.putTrustedBytes(ref, derivative.contentType(), derivative.bytes());
                log.info(
                        "Restored demo derivative in object storage [tenantId={}, productId={}, mediaId={}]",
                        tenantId,
                        productId,
                        mediaId);
            }
        } catch (StorageUnavailableException ex) {
            log.warn("Object storage unavailable while verifying demo derivative {}: {}", objectKey, ex.getMessage());
        }
    }

    private void putDerivativeToStorageIfPossible(StoredObjectRef ref, String contentType, byte[] bytes) {
        try {
            storagePort.putTrustedBytes(ref, contentType, bytes);
        } catch (StorageUnavailableException ex) {
            log.warn("Unable to upload demo derivative {} to object storage: {}", ref.objectKey(), ex.getMessage());
        }
    }

    private void ensureCollection(
            UUID tenantId,
            String slug,
            String title,
            String description,
            CollectionStatus status,
            List<UUID> productIds,
            Instant now) {
        CatalogCollection collection = collectionRepository
                .findBySlug(tenantId, slug)
                .orElseGet(() -> {
                    UUID collectionId = deterministicId(tenantId, "collection:" + slug);
                    CatalogCollection created = new CatalogCollection(
                            collectionId,
                            tenantId,
                            slug,
                            title,
                            description,
                            status,
                            1L,
                            status == CollectionStatus.PUBLISHED ? now : null,
                            1L,
                            now,
                            now);
                    collectionRepository.insert(created);
                    return created;
                });

        if (collectionRepository
                        .listCollectionProducts(tenantId, collection.id())
                        .isEmpty()
                && !productIds.isEmpty()) {
            collectionRepository.replaceCollectionProducts(tenantId, collection.id(), productIds, now);
        }
    }

    private Map<String, AttributeSeedGroup> seedKitroomFilterableAttributes(UUID tenantId, Instant now) {
        Map<String, AttributeSeedGroup> groups = new LinkedHashMap<>();
        groups.put(
                "fit",
                ensureSelectAttribute(
                        tenantId,
                        "fit",
                        "Fit",
                        List.of(
                                new AttributeValueSeed("regular", "Regular", 1),
                                new AttributeValueSeed("athletic", "Athletic", 2),
                                new AttributeValueSeed("structured", "Structured", 3)),
                        now));
        groups.put(
                "material",
                ensureSelectAttribute(
                        tenantId,
                        "material",
                        "Material",
                        List.of(
                                new AttributeValueSeed("technical_knit", "Technical Knit", 1),
                                new AttributeValueSeed("ripstop_woven", "Ripstop Woven", 2),
                                new AttributeValueSeed("merino_blend", "Merino Blend", 3)),
                        now));
        return groups;
    }

    private AttributeSeedGroup ensureSelectAttribute(
            UUID tenantId, String code, String label, List<AttributeValueSeed> values, Instant now) {
        return ensureAttribute(tenantId, code, label, true, false, values, now);
    }

    private AttributeSeedGroup ensureVariantAxisAttribute(
            UUID tenantId, String code, String label, List<AttributeValueSeed> values, Instant now) {
        return ensureAttribute(tenantId, code, label, false, true, values, now);
    }

    private AttributeSeedGroup ensureAttribute(
            UUID tenantId,
            String code,
            String label,
            boolean filterable,
            boolean variantAxis,
            List<AttributeValueSeed> values,
            Instant now) {
        AttributeDefinition def = attributeRepository
                .findAttributeByCode(tenantId, code)
                .orElseGet(() -> {
                    AttributeDefinition created = new AttributeDefinition(
                            deterministicId(tenantId, "attr:" + code),
                            tenantId,
                            code,
                            label,
                            AttributeType.SELECT,
                            filterable,
                            variantAxis,
                            1L,
                            now,
                            now);
                    attributeRepository.insertAttribute(created);
                    return created;
                });

        Map<String, AttributeValue> existingByCode = new LinkedHashMap<>();
        for (AttributeValue existing : attributeRepository.findValuesByAttributeId(tenantId, def.id())) {
            existingByCode.put(existing.code(), existing);
        }
        Map<String, UUID> valueIdsByCode = new LinkedHashMap<>();
        for (AttributeValueSeed seed : values) {
            AttributeValue existing = existingByCode.get(seed.code());
            if (existing == null) {
                AttributeValue created = new AttributeValue(
                        deterministicId(tenantId, "attrval:" + code + ":" + seed.code()),
                        tenantId,
                        def.id(),
                        seed.code(),
                        seed.label(),
                        seed.sortOrder(),
                        1L,
                        now,
                        now);
                attributeRepository.insertAttributeValue(created);
                valueIdsByCode.put(seed.code(), created.id());
            } else {
                valueIdsByCode.put(seed.code(), existing.id());
            }
        }
        return new AttributeSeedGroup(def.id(), valueIdsByCode);
    }

    private void ensureProductAttributeLinks(
            UUID tenantId, UUID productId, List<ProductAttributeValueLink> links, Instant now) {
        if (links.isEmpty()) {
            return;
        }
        if (attributeRepository.findProductAttributes(tenantId, productId).isEmpty()) {
            attributeRepository.replaceProductAttributeValues(tenantId, productId, links, now);
            productSearchRepository.refreshProductSearchVector(tenantId, productId);
        }
    }

    private void ensureKitroomProductAddonBindings(UUID tenantId, Instant now) {
        UUID patchVariantId = ensureKitroomPatchComponentVariant(tenantId, now);
        AddonDefinition printName = ensureAddonDefinition(
                tenantId,
                "print_name",
                AddonType.TEXT,
                "Player Name Print",
                15_000L,
                new TextAddonSchema(1, 20, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, true),
                null,
                now);
        AddonDefinition printNumber = ensureAddonDefinition(
                tenantId,
                "print_number",
                AddonType.NUMBER,
                "Squad Number Print",
                5_000L,
                NumberAddonSchema.defaults(),
                null,
                now);
        AddonDefinition sleevePatch = ensureAddonDefinition(
                tenantId,
                "sleeve_patch",
                AddonType.OPTION_COMPONENT,
                "Woven Sleeve Patch",
                9_900L,
                ComponentAddonSchema.INSTANCE,
                patchVariantId,
                now);
        AddonDefinition bagTag = ensureAddonDefinition(
                tenantId,
                "bag_tag_name",
                AddonType.TEXT,
                "Luggage Tag Name",
                0L,
                new TextAddonSchema(1, 16, TextCharacterClass.LATIN_ALPHANUMERIC_BASIC, false),
                null,
                now);

        productRepository
                .findBySlug(tenantId, "aero-training-knit-top")
                .ifPresent(product -> ensureProductAddonBindings(
                        tenantId,
                        product.id(),
                        List.of(
                                binding(
                                        tenantId,
                                        product.id(),
                                        printName,
                                        new ProductAddonConstraints(false, 14, null, null, null),
                                        1,
                                        now),
                                binding(tenantId, product.id(), printNumber, ProductAddonConstraints.none(), 2, now),
                                binding(tenantId, product.id(), sleevePatch, ProductAddonConstraints.none(), 3, now))));

        productRepository
                .findBySlug(tenantId, "pitch-transit-kit-duffel")
                .ifPresent(product -> ensureProductAddonBindings(
                        tenantId,
                        product.id(),
                        List.of(binding(
                                tenantId,
                                product.id(),
                                bagTag,
                                new ProductAddonConstraints(true, 12, null, null, null),
                                1,
                                now))));
    }

    private UUID ensureKitroomPatchComponentVariant(UUID tenantId, Instant now) {
        Product patchProduct = productRepository
                .findBySlug(tenantId, "kitroom-match-patch-component")
                .orElseGet(() -> {
                    Product created = new Product(
                            deterministicId(tenantId, "product:kitroom-match-patch-component"),
                            tenantId,
                            "Woven Sleeve Patch Component (Internal)",
                            "kitroom-match-patch-component",
                            "Internal draft component backing the woven sleeve patch add-on.",
                            ProductStatus.DRAFT,
                            ProductTaxClass.STANDARD,
                            "58071000",
                            "IN",
                            false,
                            null,
                            null,
                            null,
                            1L,
                            now,
                            now);
                    productRepository.insert(created);
                    return created;
                });
        UUID variantId = deterministicId(tenantId, "variant:kitroom-match-patch-component:KR-PATCH-STD");
        if (variantRepository.listByProductId(tenantId, patchProduct.id()).isEmpty()) {
            variantRepository.insertVariant(new ProductVariant(
                    variantId,
                    tenantId,
                    patchProduct.id(),
                    "KR-PATCH-STD",
                    "PATCH:STANDARD",
                    9_900L,
                    null,
                    Money.INR,
                    true,
                    15,
                    null,
                    List.of(),
                    1L,
                    now,
                    now));
            return variantId;
        }
        return variantRepository
                .listByProductId(tenantId, patchProduct.id())
                .getFirst()
                .id();
    }

    private void ensureLoomcraftProductAddonBindings(UUID tenantId, Instant now) {
        AddonDefinition note = ensureAddonDefinition(
                tenantId,
                "personal_message",
                AddonType.TEXT,
                "Personal Woven Note",
                9_900L,
                new TextAddonSchema(1, 20, TextCharacterClass.LATIN_ALPHANUMERIC_BASIC, false),
                null,
                now);
        AddonDefinition tagNum = ensureAddonDefinition(
                tenantId,
                "custom_label_number",
                AddonType.NUMBER,
                "Woven Tag Number",
                0L,
                NumberAddonSchema.defaults(),
                null,
                now);
        productRepository
                .findBySlug(tenantId, "natural-loom-tote")
                .ifPresent(product -> ensureProductAddonBindings(
                        tenantId,
                        product.id(),
                        List.of(
                                binding(tenantId, product.id(), note, ProductAddonConstraints.none(), 1, now),
                                binding(tenantId, product.id(), tagNum, ProductAddonConstraints.none(), 2, now))));
    }

    private void ensureProductAddonBindings(UUID tenantId, UUID productId, List<ProductAddonBinding> bindings) {
        if (bindings.isEmpty()
                || !addonRepository
                        .findBoundAddonsWithDetails(tenantId, productId)
                        .isEmpty()) {
            return;
        }
        addonRepository.replaceProductAddons(tenantId, productId, bindings);
    }

    private static ProductAddonBinding binding(
            UUID tenantId,
            UUID productId,
            AddonDefinition addon,
            ProductAddonConstraints constraints,
            int position,
            Instant now) {
        return new ProductAddonBinding(
                deterministicId(tenantId, "product-addon:" + productId + ":" + addon.code()),
                tenantId,
                productId,
                addon.id(),
                addon.type(),
                constraints,
                position,
                now);
    }

    private AddonDefinition ensureAddonDefinition(
            UUID tenantId,
            String code,
            AddonType type,
            String label,
            long pricePaise,
            AddonValidationSchema schema,
            UUID componentVariantId,
            Instant now) {
        return addonRepository.findByCode(tenantId, code).orElseGet(() -> {
            AddonDefinition created = new AddonDefinition(
                    deterministicId(tenantId, "addon:" + code),
                    tenantId,
                    code,
                    type,
                    label,
                    pricePaise,
                    Money.INR,
                    schema,
                    componentVariantId,
                    true,
                    1L,
                    now,
                    now);
            addonRepository.insertDefinition(created);
            return created;
        });
    }

    private void seedDemoAddon(UUID tenantId, String code, AddonType type, String label, long pricePaise, Instant now) {
        AddonValidationSchema schema = switch (type) {
            case TEXT ->
                "personal_message".equals(code)
                        ? new TextAddonSchema(1, 20, TextCharacterClass.LATIN_ALPHANUMERIC_BASIC, false)
                        : new TextAddonSchema(1, 20, TextCharacterClass.PRINT_LATIN_UPPER_DIGITS, true);
            case NUMBER -> NumberAddonSchema.defaults();
            case OPTION_COMPONENT -> ComponentAddonSchema.INSTANCE;
        };
        ensureAddonDefinition(tenantId, code, type, label, pricePaise, schema, null, now);
    }

    private static UUID deterministicId(UUID tenantId, String salt) {
        return UUID.nameUUIDFromBytes((tenantId + ":" + salt).getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record AttributeValueSeed(String code, String label, int sortOrder) {}

    private record AttributeSeedGroup(UUID attributeId, Map<String, UUID> valueIdsByCode) {
        ProductAttributeValueLink link(String valueCode) {
            return new ProductAttributeValueLink(attributeId, resolveValueId(valueCode));
        }

        OptionSelectionPair optionPair(String valueCode) {
            return new OptionSelectionPair(attributeId, resolveValueId(valueCode));
        }

        private UUID resolveValueId(String valueCode) {
            UUID valueId = valueIdsByCode.get(valueCode);
            if (valueId == null) {
                throw new IllegalStateException("Missing seeded attribute value code: " + valueCode);
            }
            return valueId;
        }
    }

    private record DemoVariantSeed(
            String sku,
            String optionSignature,
            long pricePaise,
            Long compareAtPaise,
            int weightG,
            List<OptionSelectionPair> options) {
        DemoVariantSeed(String sku, String optionSignature, long pricePaise, Long compareAtPaise, int weightG) {
            this(sku, optionSignature, pricePaise, compareAtPaise, weightG, List.of());
        }
    }

    private record DemoImageSeed(
            Motif motif, Color primaryTone, Color secondaryTone, Color backdropTop, String altText, String variantSku) {
        DemoImageSeed(Motif motif, Color primaryTone, Color secondaryTone, Color backdropTop, String altText) {
            this(motif, primaryTone, secondaryTone, backdropTop, altText, null);
        }
    }
}
