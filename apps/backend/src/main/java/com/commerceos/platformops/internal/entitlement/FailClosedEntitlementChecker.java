package com.commerceos.platformops.internal.entitlement;

import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.CommerceOsException;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Phase 1C fail-closed entitlement checker stub.
 * Refuses feature and quota checks until initial plans/entitlements are seeded in Phase 2B,
 * SaaS billing is implemented in Phase 10D, and runtime {@code usage_counters} entitlement
 * enforcement is implemented in Phase 10E (Phase 4D covers customer/address/privacy infrastructure).
 */
@Service
public class FailClosedEntitlementChecker implements EntitlementChecker {

    @Override
    public void requireFeatureEnabled(UUID tenantId, String featureCode) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (featureCode == null || featureCode.isBlank()) {
            throw new IllegalArgumentException("featureCode must not be blank");
        }
        throw CommerceOsException.forbidden("Entitlement verification failed: feature access is not granted");
    }

    @Override
    public void requireWithinLimit(UUID tenantId, String entitlementKey, long requestedUnits) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (entitlementKey == null || entitlementKey.isBlank()) {
            throw new IllegalArgumentException("entitlementKey must not be blank");
        }
        if (requestedUnits < 0L) {
            throw new IllegalArgumentException("requestedUnits must be >= 0");
        }
        throw CommerceOsException.forbidden("Entitlement verification failed: quota limit cannot be verified");
    }
}
