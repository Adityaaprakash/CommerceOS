package com.commerceos.platformops.application;

import java.time.Instant;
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
            List<PlanEntitlement> entitlements,
            BillingInterval billingInterval,
            boolean trialEligible,
            boolean pricingProvisional,
            boolean availableForNewSubscriptions,
            Instant effectiveFrom,
            Instant effectiveUntil) {

        public PlanDefinition(
                UUID id,
                String code,
                int version,
                String name,
                long monthlyPricePaise,
                String currency,
                String status,
                List<PlanEntitlement> entitlements) {
            this(
                    id,
                    code,
                    version,
                    name,
                    monthlyPricePaise,
                    currency,
                    status,
                    entitlements,
                    BillingInterval.MONTHLY,
                    "STARTER".equalsIgnoreCase(code),
                    true,
                    "ACTIVE".equalsIgnoreCase(status),
                    null,
                    null);
        }

        public boolean isAvailableAt(Instant now) {
            if (!"ACTIVE".equalsIgnoreCase(status) || !availableForNewSubscriptions) {
                return false;
            }
            if (effectiveFrom != null && now.isBefore(effectiveFrom)) {
                return false;
            }
            return effectiveUntil == null || now.isBefore(effectiveUntil);
        }

        public Optional<PlanEntitlement> entitlement(String featureCode) {
            return entitlements.stream()
                    .filter(e -> e.featureCode().equals(featureCode))
                    .findFirst();
        }
    }
}
