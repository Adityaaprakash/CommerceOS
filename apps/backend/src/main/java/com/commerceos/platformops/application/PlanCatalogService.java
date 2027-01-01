package com.commerceos.platformops.application;

import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.internal.plan.PlanCatalogRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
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

    public Optional<PlanDefinition> findPlanById(UUID planId) {
        return repository.findById(planId);
    }

    /**
     * Authoritatively resolves a commercial plan/version selectable for new subscriptions at {@code now}.
     * Rejects unknown, {@code LEGACY}, {@code ARCHIVED}, unavailable, or out-of-window plans.
     */
    public PlanDefinition resolveSelectablePlan(String code, Integer version, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        if (code == null || code.isBlank()) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Plan code must not be blank.");
        }
        String normalizedCode = code.trim();
        Optional<PlanDefinition> found = version == null
                ? repository.findActiveByCode(normalizedCode)
                : repository.findByCodeAndVersion(normalizedCode, version);
        PlanDefinition plan = found.orElseThrow(() ->
                CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Selected plan or version is not available."));
        if (!plan.isAvailableAt(now)) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Selected plan is not currently available for new subscriptions.");
        }
        return plan;
    }
}
