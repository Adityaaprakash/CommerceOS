package com.commerceos.tenancy.internal.seed;

import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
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
 * Local-only idempotent seeder establishing two independent fictional reference tenants
 * ({@code kitroom} and {@code loomcraft}) without fabricating live payment readiness.
 */
@Configuration(proxyBeanMethods = false)
@Profile("local & !prod & !worker")
@ConditionalOnProperty(prefix = "commerceos.tenancy", name = "seed-demo-tenants", havingValue = "true")
public class DevDemoTenantSeeder {

    private static final Logger log = LoggerFactory.getLogger(DevDemoTenantSeeder.class);

    private final TenantProvisioningService provisioningService;
    private final TenancyJdbcRepository tenancyRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final TenancyProperties properties;
    private final Environment environment;
    private final Clock clock;

    public DevDemoTenantSeeder(
            TenantProvisioningService provisioningService,
            TenancyJdbcRepository tenancyRepository,
            TenantTransactionExecutor tenantTxExecutor,
            TenancyProperties properties,
            Environment environment,
            Clock clock) {
        this.provisioningService = Objects.requireNonNull(provisioningService, "provisioningService must not be null");
        this.tenancyRepository = Objects.requireNonNull(tenancyRepository, "tenancyRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE - 20)
    public void seedLocalDemoTenants() {
        if (Arrays.asList(environment.getActiveProfiles()).contains("prod") || !properties.seedDemoTenants()) {
            throw new IllegalStateException("Demo tenant seeding is forbidden in production profiles.");
        }

        ProvisionTenantResult kitroom = provisioningService.provisionTenant(new ProvisionTenantCommand(
                "local-demo-kitroom-v1",
                "kitroom",
                "Kitroom",
                "Asia/Kolkata",
                "hello@kitroom.example",
                "Kitroom Apparel Pvt. Ltd. (Demo)",
                "Technical sportswear, matchday kits & training essentials"));

        ProvisionTenantResult loomcraft = provisioningService.provisionTenant(new ProvisionTenantCommand(
                "local-demo-loomcraft-v1",
                "loomcraft",
                "Loomcraft Goods",
                "Asia/Kolkata",
                "care@loomcraft.example",
                "Loomcraft Goods Pvt. Ltd. (Demo)",
                "Everyday Canvas, Home Linen & Craft Essentials"));

        if (!kitroom.storefrontPublished()) {
            provisioningService.publishStorefront(kitroom.tenantId(), "system:local-demo-seeder");
        }
        if (!loomcraft.storefrontPublished()) {
            provisioningService.publishStorefront(loomcraft.tenantId(), "system:local-demo-seeder");
        }

        Instant now = clock.instant();
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                kitroom.tenantId(),
                () -> tenancyRepository.fillMissingDemoDisclosuresIfBlank(
                        kitroom.tenantId(),
                        "+91-80-4100-2200",
                        "Aarav Kulkarni (Demo Officer)",
                        "grievance@kitroom.example",
                        now));
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                loomcraft.tenantId(),
                () -> tenancyRepository.fillMissingDemoDisclosuresIfBlank(
                        loomcraft.tenantId(),
                        "+91-80-4100-3300",
                        "Meera Nair (Demo Officer)",
                        "grievance@loomcraft.example",
                        now));

        log.info("Verified local demo tenants ready: [{}, {}]", kitroom.primaryHost(), loomcraft.primaryHost());
    }
}
