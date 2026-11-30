package com.commerceos.platformops.application;

import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.internal.plan.PlanCatalogRepository;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Exposes seeded SaaS plans and provisional entitlement matrices while runtime subscription
 * quota enforcement remains fail-closed until billing/usage counters ship.
 */
@Service
public class PlanCatalogService {

    private final PlanCatalogRepository repository;

    public PlanCatalogService(PlanCatalogRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
    }

    public List<PlanDefinition> listActivePlans() {
        return repository.findAllActiveWithEntitlements();
    }

    public Optional<PlanDefinition> findActivePlan(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        return repository.findActiveByCode(code.trim());
    }
}
