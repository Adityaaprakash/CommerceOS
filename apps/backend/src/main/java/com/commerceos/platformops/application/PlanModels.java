package com.commerceos.platformops.application;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Read-only application facade exposing versioned SaaS plan and provisional entitlement catalog definitions.
 */
public final class PlanModels {

    private PlanModels() {}

    public record PlanEntitlement(String featureCode, Long limitValue, boolean enabled) {}

    public record PlanDefinition(
            UUID id,
            String code,
            int version,
            String name,
            long monthlyPricePaise,
            String currency,
            String status,
            List<PlanEntitlement> entitlements) {

        public Optional<PlanEntitlement> entitlement(String featureCode) {
            return entitlements.stream()
                    .filter(e -> e.featureCode().equals(featureCode))
                    .findFirst();
        }
    }
}
