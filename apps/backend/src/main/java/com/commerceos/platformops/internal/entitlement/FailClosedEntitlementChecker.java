package com.commerceos.platformops.internal.entitlement;

import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.CommerceOsException;
import java.util.Objects;
import java.util.UUID;

/**
 * Legacy pre-10E fail-closed entitlement checker strategy preserved for explicit fail-closed SPI
 * tests after {@link AuthoritativeEntitlementChecker} replaced it as the primary runtime
 * {@link EntitlementChecker} bean in Phase 10E.
 */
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

    @Override
    public void requireActiveEntitlementAccess(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        throw CommerceOsException.forbidden("Entitlement verification failed: active subscription cannot be verified");
    }

    @Override
    public boolean hasFeatureEnabled(UUID tenantId, String featureCode) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (featureCode == null || featureCode.isBlank()) {
            throw new IllegalArgumentException("featureCode must not be blank");
        }
        return false;
    }

    @Override
    public String resolveEnforcementGateStatus(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return "SUBSCRIPTION_INACTIVE";
    }
}
