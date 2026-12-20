package com.commerceos.checkout.internal.seed;

import com.commerceos.checkout.domain.ShippingRatePolicy.Method;
import com.commerceos.checkout.domain.ShippingZone;
import com.commerceos.checkout.internal.persistence.ShippingZoneJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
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
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Local-only idempotent shipping-zone seeder enabling merchant-configured PIN serviceability
 * checks for {@code kitroom} and {@code loomcraft}. Strictly forbidden in {@code prod} or {@code worker}.
 */
@Configuration(proxyBeanMethods = false)
@Profile("local & !prod & !worker")
@ConditionalOnProperty(prefix = "commerceos.catalog", name = "seed-demo-catalog", havingValue = "true")
public class DevDemoShippingSeeder {

    private static final Logger log = LoggerFactory.getLogger(DevDemoShippingSeeder.class);

    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ShippingZoneJdbcRepository zoneRepository;
    private final JsonMapper jsonMapper;
    private final Environment environment;
    private final Clock clock;
    private final boolean seedEnabled;

    public DevDemoShippingSeeder(
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            ShippingZoneJdbcRepository zoneRepository,
            JsonMapper jsonMapper,
            Environment environment,
            Clock clock,
            @Value("${commerceos.catalog.seed-demo-catalog:false}") boolean seedEnabled) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.zoneRepository = Objects.requireNonNull(zoneRepository, "zoneRepository must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.seedEnabled = seedEnabled;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE)
    public void seedDemoShippingZones() {
        if (Arrays.asList(environment.getActiveProfiles()).contains("prod") || !seedEnabled) {
            throw new IllegalStateException("Demo shipping zone seeding is forbidden in production profiles.");
        }
        tenantDirectory.findTenantBySlug("kitroom").ifPresent(t -> seedKitroomZones(t.id()));
        tenantDirectory.findTenantBySlug("loomcraft").ifPresent(t -> seedLoomcraftZones(t.id()));
    }

    private void seedKitroomZones(UUID tenantId) {
        Instant now = clock.instant();
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            zoneRepository.lockZoneConfiguration(tenantId);
            if (zoneRepository.hasActiveZones(tenantId)) {
                return;
            }
            insertZone(tenantId, "Metro COD Express (Demo)", List.of("560001", "560038", "110001"), 6_000L, true, now);
            insertZone(tenantId, "West Prepaid Zone (Demo)", List.of("400001"), 7_500L, false, now);
        });
        log.info("Verified local demo shipping zones for kitroom [tenantId={}]", tenantId);
    }

    private void seedLoomcraftZones(UUID tenantId) {
        Instant now = clock.instant();
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            zoneRepository.lockZoneConfiguration(tenantId);
            if (zoneRepository.hasActiveZones(tenantId)) {
                return;
            }
            insertZone(
                    tenantId,
                    "Jaipur & National Craft Dispatch (Demo)",
                    List.of("302001", "560001", "110001"),
                    8_000L,
                    true,
                    now);
        });
        log.info("Verified local demo shipping zones for loomcraft [tenantId={}]", tenantId);
    }

    private void insertZone(
            UUID tenantId, String name, List<String> pins, long flatChargePaise, boolean codEnabled, Instant now) {
        ObjectNode postalRules = jsonMapper.createObjectNode();
        ArrayNode pinArray = postalRules.putArray("pins");
        for (String pin : pins) {
            pinArray.add(pin);
        }
        ObjectNode rateRules = jsonMapper.createObjectNode();
        rateRules.put("flatChargePaise", flatChargePaise);
        ObjectNode codRules = jsonMapper.createObjectNode();
        codRules.put("enabled", codEnabled);

        UUID id = UUID.nameUUIDFromBytes((tenantId + ":shipping-zone:" + name).getBytes(StandardCharsets.UTF_8));
        zoneRepository.insert(new ShippingZone(
                id, tenantId, name, postalRules, Method.FLAT, rateRules, codRules, true, 1L, now, now));
    }
}
