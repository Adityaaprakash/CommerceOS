package com.commerceos.storefront.internal.seed;

import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.storefront.domain.PageSection;
import com.commerceos.storefront.domain.PageSectionType;
import com.commerceos.storefront.domain.PageSeo;
import com.commerceos.storefront.domain.PageStatus;
import com.commerceos.storefront.domain.StorefrontPage;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.internal.config.StorefrontProperties;
import com.commerceos.storefront.internal.persistence.StorefrontJdbcRepository;
import com.commerceos.tenancy.application.TenantDirectory;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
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
 * {@code loomcraft}) have verified baseline storefront configuration without fabricating legal or
 * compliance policy pages.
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
    @Order(Ordered.LOWEST_PRECEDENCE)
    public void seedLocalDemoStorefronts() {
        if (Arrays.asList(environment.getActiveProfiles()).contains("prod") || !properties.seedDemoStorefront()) {
            throw new IllegalStateException("Demo storefront seeding is forbidden in production profiles.");
        }

        seedTenantStorefront("kitroom", "Kitroom Apparel", "Demo storefront showcasing matchday apparel.");
        seedTenantStorefront("loomcraft", "Loomcraft Goods", "Demo storefront showcasing woven home & canvas goods.");
    }

    private void seedTenantStorefront(String slug, String displayName, String aboutSummary) {
        tenantDirectory.findTenantBySlug(slug).ifPresent(tenant -> {
            Instant now = clock.instant();
            tenantTxExecutor.executeInTenantTransactionWithoutResult(tenant.id(), () -> {
                storefrontRepository.ensureInitialStorefrontDefaults(tenant.id(), displayName, aboutSummary, now);
                if (storefrontRepository
                        .findPublishedPageBySlug(tenant.id(), "about")
                        .isEmpty()) {
                    UUID aboutId = UUID.nameUUIDFromBytes(
                            (tenant.id() + ":page:about:local").getBytes(StandardCharsets.UTF_8));
                    storefrontRepository.insertPage(new StorefrontPage(
                            aboutId,
                            tenant.id(),
                            "about",
                            null,
                            "About " + displayName,
                            StorefrontSchemaPolicy.validateSeo(new PageSeo("About " + displayName, aboutSummary)),
                            StorefrontSchemaPolicy.sanitizeBodyText(
                                    aboutSummary + " Local reference fixture; not a commercial store."),
                            PageStatus.PUBLISHED,
                            now,
                            1L,
                            now,
                            now));
                    UUID heroId = UUID.nameUUIDFromBytes((aboutId + ":0").getBytes(StandardCharsets.UTF_8));
                    storefrontRepository.insertPageSection(new PageSection(
                            heroId,
                            tenant.id(),
                            aboutId,
                            PageSectionType.HERO,
                            0,
                            StorefrontSchemaPolicy.validateSectionProps(
                                    PageSectionType.HERO,
                                    Map.of(
                                            "heading",
                                            "About " + displayName,
                                            "subheading",
                                            aboutSummary,
                                            "ctaLabel",
                                            "Shop All",
                                            "ctaHref",
                                            "/products")),
                            1,
                            now,
                            now));
                }
            });
            log.info("Verified local demo storefront baseline for {}", slug);
        });
    }
}
