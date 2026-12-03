package com.commerceos.customers.application;

import com.commerceos.customers.domain.CustomerLifecycleStatus;
import com.commerceos.customers.domain.CustomerRecord;
import com.commerceos.customers.internal.persistence.CustomerJdbcRepository;
import com.commerceos.identity.application.ShopperIdentityPort;
import com.commerceos.identity.application.ShopperIdentityPort.ShopperIdentityView;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.ShopperRegisteredEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Coordinates idempotent customer profile initialization both inside storefront registration
 * transactions ({@link ShopperRegisteredEvent}) and lazily for verified Phase 2 shoppers.
 */
@Service
public class CustomerInitializationService {

    private final CustomerJdbcRepository customerRepository;
    private final ShopperIdentityPort shopperIdentityPort;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public CustomerInitializationService(
            CustomerJdbcRepository customerRepository,
            ShopperIdentityPort shopperIdentityPort,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.customerRepository = Objects.requireNonNull(customerRepository, "customerRepository must not be null");
        this.shopperIdentityPort = Objects.requireNonNull(shopperIdentityPort, "shopperIdentityPort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    @EventListener
    public void onShopperRegistered(ShopperRegisteredEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        Instant now = event.occurredAt() != null ? event.occurredAt() : clock.instant();
        CustomerRecord candidate = new CustomerRecord(
                UUID.randomUUID(),
                event.tenantId(),
                event.shopperIdentityId(),
                event.normalizedEmail(),
                event.displayName(),
                null,
                CustomerLifecycleStatus.ACTIVE,
                false,
                null,
                1L,
                now,
                now);
        Optional<CustomerRecord> inserted = customerRepository.insertIfAbsentForShopper(candidate);
        if (inserted.isPresent() && meterRegistry != null) {
            Counter.builder("commerceos.customers.profile.initialized")
                    .tag("source", "registration")
                    .register(meterRegistry)
                    .increment();
        }
    }

    /**
     * Resolves an existing customer or idempotently initializes one for an eligible verified
     * shopper inside an already-open tenant transaction.
     */
    public CustomerRecord ensureCustomerInCurrentTx(UUID tenantId, UUID shopperIdentityId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shopperIdentityId, "shopperIdentityId must not be null");

        Optional<CustomerRecord> existing = customerRepository.findByShopperIdentityId(tenantId, shopperIdentityId);
        if (existing.isPresent()) {
            return existing.get();
        }

        ShopperIdentityView identity = shopperIdentityPort
                .findShopperById(tenantId, shopperIdentityId)
                .filter(v -> v.active() && v.emailVerified())
                .orElseThrow(() -> CommerceOsException.forbidden("Active verified shopper identity is required."));

        Instant now = clock.instant();
        CustomerRecord candidate = new CustomerRecord(
                UUID.randomUUID(),
                tenantId,
                shopperIdentityId,
                identity.normalizedEmail(),
                identity.displayName(),
                null,
                CustomerLifecycleStatus.ACTIVE,
                false,
                null,
                1L,
                now,
                now);
        Optional<CustomerRecord> inserted = customerRepository.insertIfAbsentForShopper(candidate);
        if (inserted.isPresent()) {
            if (meterRegistry != null) {
                Counter.builder("commerceos.customers.profile.initialized")
                        .tag("source", "lazy")
                        .register(meterRegistry)
                        .increment();
            }
            return inserted.get();
        }
        return customerRepository
                .findByShopperIdentityId(tenantId, shopperIdentityId)
                .orElseThrow();
    }
}
