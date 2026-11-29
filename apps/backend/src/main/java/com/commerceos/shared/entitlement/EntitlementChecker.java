package com.commerceos.shared.entitlement;

import java.util.UUID;

/**
 * Subscription entitlement boundary enforced by platformops. Fail-closed until Phase 10E plans/billing exist.
 */
public interface EntitlementChecker {

    void requireFeatureEnabled(UUID tenantId, String featureCode);

    void requireWithinLimit(UUID tenantId, String entitlementKey, long requestedUnits);
}
