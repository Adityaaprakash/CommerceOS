package com.commerceos.storefront.internal.seed;

import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.storefront.domain.PageSection;
import com.commerceos.storefront.domain.PageSectionType;
import com.commerceos.storefront.domain.PageSeo;
import com.commerceos.storefront.domain.PageStatus;
import com.commerceos.storefront.domain.StorefrontPage;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.domain.ThemeFooterConfig;
import com.commerceos.storefront.domain.ThemeNavItem;
import com.commerceos.storefront.domain.ThemeSettings;
import com.commerceos.storefront.internal.config.StorefrontProperties;
import com.commerceos.storefront.internal.persistence.StorefrontJdbcRepository;
import com.commerceos.tenancy.application.TenantDirectory;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;

/**
 * Local-only idempotent seeder ensuring fictional reference storefronts ({@code kitroom} and
 * {@code loomcraft}) have distinct branding presets, domain-neutral navigation, and clearly labeled
 * fictional demonstration policy pages without fabricating statutory compliance claims.
 */
@Configuration(proxyBeanMethods = false)
@Profile("local & !prod & !worker")
@ConditionalOnProperty(prefix = "commerceos.storefront", name = "seed-demo-storefront", havingValue = "true")
public class DevDemoStorefrontSeeder {

    private static final Logger log = LoggerFactory.getLogger(DevDemoStorefrontSeeder.class);

    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final StorefrontJdbcRepository storefrontRepository;
    private final StorefrontProperties properties;
    private final Environment environment;
    private final Clock clock;

    public DevDemoStorefrontSeeder(
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            StorefrontJdbcRepository storefrontRepository,
            StorefrontProperties properties,
            Environment environment,
            Clock clock) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.storefrontRepository =
                Objects.requireNonNull(storefrontRepository, "storefrontRepository must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE - 10)
    public void seedLocalDemoStorefronts() {
        if (Arrays.asList(environment.getActiveProfiles()).contains("prod") || !properties.seedDemoStorefront()) {
            throw new IllegalStateException("Demo storefront seeding is forbidden in production profiles.");
        }

        seedKitroomStorefront();
        seedLoomcraftStorefront();
    }

    private void seedKitroomStorefront() {
        seedTenantStorefront(
                new DemoStorefrontSeedSpec(
                        "kitroom",
                        "Kitroom Apparel",
                        "Technical sportswear, matchday knit layers & field carry essentials (Demo)",
                        "EDITORIAL_DEFAULT",
                        StorefrontSchemaPolicy.validateThemeSettings(new ThemeSettings(
                                "Kitroom Apparel",
                                "#171717",
                                "#FFFFFF",
                                "GEIST",
                                "EDITORIAL",
                                List.of(
                                        new ThemeNavItem("Collections", "/collections"),
                                        new ThemeNavItem("About", "/pages/about"),
                                        new ThemeNavItem("Shipping", "/pages/shipping-and-delivery"),
                                        new ThemeNavItem("Returns", "/pages/returns-and-refunds")),
                                new ThemeFooterConfig(
                                        "Technical sportswear and field apparel. Fictional demonstration store.",
                                        true))),
                        "Field Essentials Collection Now Open",
                        "/collections/field-essentials",
                        "Precision Built for the Touchline",
                        "Lightweight knit layers, weather-ready outerwear, and field carry accessories crafted for outdoor training.",
                        "Explore Collections",
                        "/collections",
                        "Field Essentials",
                        "Latest Releases",
                        List.of("Transparent INR Pricing", "Demo Reference Catalog", "Dedicated Grievance Contact"),
                        List.of(
                                new DemoPageSeed(
                                        "about",
                                        "About Kitroom Apparel",
                                        "Fictional sportswear demonstration storefront built on CommerceOS.",
                                        "## About Kitroom Apparel (Demo Storefront)\n\n"
                                                + "Kitroom Apparel is an independent fictional demonstration storefront "
                                                + "running on CommerceOS to showcase white-label apparel merchandising.\n\n"
                                                + "- Breathable training knits and weather-sealed outerwear for field utility.\n"
                                                + "- Product pricing is displayed transparently in INR minor-unit format.\n"
                                                + "- Notice: Synthetic reference fixture, not a live commercial store."),
                                new DemoPageSeed(
                                        "shipping-and-delivery",
                                        "Shipping & Delivery",
                                        "Fictional demonstration shipping timelines for Kitroom Apparel.",
                                        "## Fictional Demonstration Shipping Policy\n\n"
                                                + "This policy is synthetic demonstration content illustrating storefront "
                                                + "delivery disclosures.\n\n"
                                                + "- Standard dispatch timeline (Demo): 2 to 4 business days.\n"
                                                + "- Delivery availability is verified per PIN code during checkout.\n"
                                                + "- Email [hello@kitroom.example](mailto:hello@kitroom.example) for info."),
                                new DemoPageSeed(
                                        "returns-and-refunds",
                                        "Returns & Refunds",
                                        "Fictional demonstration return and refund rules for Kitroom Apparel.",
                                        "## Fictional Demonstration Returns & Refunds Policy\n\n"
                                                + "All terms below are fictional demonstration fixtures and not legal advice.\n\n"
                                                + "- Unworn apparel illustrates a 7-calendar-day post-delivery return window.\n"
                                                + "- Customized items remain eligible for defective or damaged claims.\n"
                                                + "- Browse [Field Essentials](/collections/field-essentials) or review "
                                                + "[Seller Information](/pages/seller-information)."),
                                new DemoPageSeed(
                                        "privacy-policy",
                                        "Privacy Policy",
                                        "Fictional demonstration shopper privacy notice for Kitroom Apparel.",
                                        "## Fictional Demonstration Privacy Notice\n\n"
                                                + "Outlines tenant-isolated shopper data practices for "
                                                + "**Kitroom Apparel Pvt. Ltd. (Demo)**.\n\n"
                                                + "- Shopper credentials and cookies stay isolated per storefront origin.\n"
                                                + "- Direct test inquiries to [hello@kitroom.example](mailto:hello@kitroom.example).\n"
                                                + "- Statutory CA/GST and DPDP review remain required before commercial launch."),
                                new DemoPageSeed(
                                        "terms-and-conditions",
                                        "Terms & Conditions",
                                        "Fictional demonstration terms of use for Kitroom Apparel.",
                                        "## Fictional Demonstration Terms & Conditions\n\n"
                                                + "By browsing this local reference storefront, you are viewing a "
                                                + "multi-tenant CommerceOS demonstration environment.\n\n"
                                                + "- Orders, payments, and shipping statements are simulated.\n"
                                                + "- See [Seller Information](/pages/seller-information) for disclosures."),
                                new DemoPageSeed(
                                        "seller-information",
                                        "Seller Information",
                                        "Configured merchant entity and grievance redressal record for Kitroom Apparel.",
                                        "## Fictional Demonstration Seller Disclosure\n\n"
                                                + "Configured merchant entity and customer escalation contacts appear below."))));
    }

    private void seedLoomcraftStorefront() {
        seedTenantStorefront(
                new DemoStorefrontSeedSpec(
                        "loomcraft",
                        "Loomcraft Goods",
                        "Unbleached woven canvas carry goods & tactile home textiles (Demo)",
                        "WARM_CRAFT",
                        StorefrontSchemaPolicy.validateThemeSettings(new ThemeSettings(
                                "Loomcraft Goods",
                                "#0F4C5C",
                                "#FFFFFF",
                                "INTER",
                                "SHOWCASE",
                                List.of(
                                        new ThemeNavItem("Collections", "/collections"),
                                        new ThemeNavItem("Craft Story", "/pages/about"),
                                        new ThemeNavItem("Shipping", "/pages/shipping-and-delivery"),
                                        new ThemeNavItem("Privacy", "/pages/privacy-policy")),
                                new ThemeFooterConfig(
                                        "Small-batch woven canvas carry goods and table linens. Fictional demo.",
                                        true))),
                        "Natural Canvas Carry Edit Available Now",
                        "/collections/natural-canvas",
                        "Tactile Objects for Everyday Craft",
                        "Heavyweight 18oz organic canvas carryall totes, slub table linens, and studio aprons woven for enduring daily use.",
                        "Browse Natural Canvas",
                        "/collections/natural-canvas",
                        "Curated Textile Collections",
                        "Small-Batch Editions",
                        List.of("18oz Unbleached Organic Canvas", "Transparent INR Pricing", "Demo Craft Storefront"),
                        List.of(
                                new DemoPageSeed(
                                        "about",
                                        "About Loomcraft Goods",
                                        "Fictional craft and home textile demonstration storefront on CommerceOS.",
                                        "## About Loomcraft Goods (Demo Storefront)\n\n"
                                                + "Loomcraft Goods is an independent fictional textile and carry-goods "
                                                + "merchant demonstrating white-label storefront reuse.\n\n"
                                                + "- Focuses on unbleached cotton canvas bags, table linens, and studio goods.\n"
                                                + "- Notice: Synthetic reference fixture, not a live commercial store."),
                                new DemoPageSeed(
                                        "shipping-and-delivery",
                                        "Shipping & Delivery",
                                        "Fictional demonstration shipping information for Loomcraft Goods.",
                                        "## Fictional Demonstration Shipping Information\n\n"
                                                + "This synthetic policy illustrates Loomcraft Goods delivery disclosures.\n\n"
                                                + "- Home linens and canvas bags illustrate 3 to 5 business day dispatch.\n"
                                                + "- Contact customer care at [care@loomcraft.example](mailto:care@loomcraft.example)."),
                                new DemoPageSeed(
                                        "returns-and-refunds",
                                        "Returns & Refunds",
                                        "Fictional demonstration return terms for Loomcraft Goods.",
                                        "## Fictional Demonstration Return & Exchange Terms\n\n"
                                                + "Terms below are fictional demonstration content, not commercial policy.\n\n"
                                                + "- Unused woven textiles illustrate a 7-day return window.\n"
                                                + "- Explore [Natural Canvas Carry](/collections/natural-canvas) or see "
                                                + "[Seller Information](/pages/seller-information)."),
                                new DemoPageSeed(
                                        "privacy-policy",
                                        "Privacy Policy",
                                        "Fictional demonstration shopper privacy notice for Loomcraft Goods.",
                                        "## Fictional Demonstration Privacy Notice\n\n"
                                                + "Describes isolated shopper handling for "
                                                + "**Loomcraft Goods Pvt. Ltd. (Demo)**.\n\n"
                                                + "- Storefront sessions and published catalog records remain strictly isolated.\n"
                                                + "- Direct test inquiries to [care@loomcraft.example](mailto:care@loomcraft.example)."),
                                new DemoPageSeed(
                                        "terms-and-conditions",
                                        "Terms & Conditions",
                                        "Fictional demonstration storefront terms for Loomcraft Goods.",
                                        "## Fictional Demonstration Terms & Conditions\n\n"
                                                + "Pricing, stock, and delivery statements serve local verification only."),
                                new DemoPageSeed(
                                        "seller-information",
                                        "Seller Information",
                                        "Configured merchant entity and grievance redressal record for Loomcraft Goods.",
                                        "## Fictional Demonstration Seller Disclosure\n\n"
                                                + "Merchant support and grievance contacts for Loomcraft Goods appear below."))));
    }

    private void seedTenantStorefront(DemoStorefrontSeedSpec spec) {
        tenantDirectory.findTenantBySlug(spec.slug()).ifPresent(tenant -> {
            Instant now = clock.instant();
            tenantTxExecutor.executeInTenantTransactionWithoutResult(tenant.id(), () -> {
                storefrontRepository.ensureInitialStorefrontDefaults(
                        tenant.id(), spec.displayName(), spec.tagline(), now);
                storefrontRepository.updateBaselineThemeIfUnmodified(
                        tenant.id(), spec.presetCode(), spec.themeSettings(), now);

                storefrontRepository
                        .findPublishedPageBySlug(tenant.id(), "home")
                        .ifPresent(home -> {
                            storefrontRepository.updateBaselinePageSectionProps(
                                    tenant.id(),
                                    home.id(),
                                    0,
                                    PageSectionType.ANNOUNCEMENT,
                                    StorefrontSchemaPolicy.validateSectionProps(
                                            PageSectionType.ANNOUNCEMENT,
                                            Map.of("text", spec.announcementText(), "href", spec.announcementHref())),
                                    now);
                            storefrontRepository.updateBaselinePageSectionProps(
                                    tenant.id(),
                                    home.id(),
                                    1,
                                    PageSectionType.HERO,
                                    StorefrontSchemaPolicy.validateSectionProps(
                                            PageSectionType.HERO,
                                            Map.of(
                                                    "heading",
                                                    spec.heroHeading(),
                                                    "subheading",
                                                    spec.heroSubheading(),
                                                    "ctaLabel",
                                                    spec.heroCtaLabel(),
                                                    "ctaHref",
                                                    spec.heroCtaHref())),
                                    now);
                            storefrontRepository.updateBaselinePageSectionProps(
                                    tenant.id(),
                                    home.id(),
                                    2,
                                    PageSectionType.FEATURED_COLLECTIONS,
                                    StorefrontSchemaPolicy.validateSectionProps(
                                            PageSectionType.FEATURED_COLLECTIONS,
                                            Map.of("heading", spec.collectionsHeading(), "maxItems", 4)),
                                    now);
                            storefrontRepository.updateBaselinePageSectionProps(
                                    tenant.id(),
                                    home.id(),
                                    3,
                                    PageSectionType.NEW_ARRIVALS,
                                    StorefrontSchemaPolicy.validateSectionProps(
                                            PageSectionType.NEW_ARRIVALS,
                                            Map.of("heading", spec.arrivalsHeading(), "maxItems", 8)),
                                    now);
                            storefrontRepository.updateBaselinePageSectionProps(
                                    tenant.id(),
                                    home.id(),
                                    4,
                                    PageSectionType.TRUST_POLICY_STRIP,
                                    StorefrontSchemaPolicy.validateSectionProps(
                                            PageSectionType.TRUST_POLICY_STRIP, Map.of("items", spec.trustItems())),
                                    now);
                        });

                for (DemoPageSeed pageSpec : spec.pages()) {
                    storefrontRepository
                            .findPublishedPageBySlug(tenant.id(), pageSpec.slug())
                            .ifPresentOrElse(
                                    existing -> {
                                        if ("about".equals(pageSpec.slug()) && existing.version() == 1L) {
                                            storefrontRepository.updateBaselinePageSectionProps(
                                                    tenant.id(),
                                                    existing.id(),
                                                    0,
                                                    PageSectionType.HERO,
                                                    StorefrontSchemaPolicy.validateSectionProps(
                                                            PageSectionType.HERO,
                                                            Map.of(
                                                                    "heading",
                                                                    pageSpec.title(),
                                                                    "subheading",
                                                                    pageSpec.seoDescription(),
                                                                    "ctaLabel",
                                                                    "Explore Collections",
                                                                    "ctaHref",
                                                                    "/collections")),
                                                    now);
                                        }
                                    },
                                    () -> {
                                        UUID pageId = UUID.nameUUIDFromBytes(
                                                (tenant.id() + ":page:" + pageSpec.slug() + ":local")
                                                        .getBytes(StandardCharsets.UTF_8));
                                        storefrontRepository.insertPage(new StorefrontPage(
                                                pageId,
                                                tenant.id(),
                                                pageSpec.slug(),
                                                null,
                                                pageSpec.title(),
                                                StorefrontSchemaPolicy.validateSeo(
                                                        new PageSeo(pageSpec.title(), pageSpec.seoDescription())),
                                                StorefrontSchemaPolicy.sanitizeBodyText(pageSpec.bodyText()),
                                                PageStatus.PUBLISHED,
                                                now,
                                                1L,
                                                now,
                                                now));
                                        if ("about".equals(pageSpec.slug())) {
                                            UUID heroId = UUID.nameUUIDFromBytes(
                                                    (pageId + ":0").getBytes(StandardCharsets.UTF_8));
                                            storefrontRepository.insertPageSection(new PageSection(
                                                    heroId,
                                                    tenant.id(),
                                                    pageId,
                                                    PageSectionType.HERO,
                                                    0,
                                                    StorefrontSchemaPolicy.validateSectionProps(
                                                            PageSectionType.HERO,
                                                            Map.of(
                                                                    "heading",
                                                                    pageSpec.title(),
                                                                    "subheading",
                                                                    pageSpec.seoDescription(),
                                                                    "ctaLabel",
                                                                    "Explore Collections",
                                                                    "ctaHref",
                                                                    "/collections")),
                                                    1,
                                                    now,
                                                    now));
                                        }
                                    });
                }
            });
            log.info("Verified local demo storefront baseline and policy pages for {}", spec.slug());
        });
    }

    private record DemoPageSeed(String slug, String title, String seoDescription, String bodyText) {}

    private record DemoStorefrontSeedSpec(
            String slug,
            String displayName,
            String tagline,
            String presetCode,
            ThemeSettings themeSettings,
            String announcementText,
            String announcementHref,
            String heroHeading,
            String heroSubheading,
            String heroCtaLabel,
            String heroCtaHref,
            String collectionsHeading,
            String arrivalsHeading,
            List<String> trustItems,
            List<DemoPageSeed> pages) {}
}
