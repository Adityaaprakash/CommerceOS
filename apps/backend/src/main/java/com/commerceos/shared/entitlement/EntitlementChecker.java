package com.commerceos.shared.entitlement;

import java.util.UUID;

/**
 * Authoritative runtime entitlement verification SPI backed by PostgreSQL plan, subscription,
 * and quota enforcement policies. Implementations must always fail closed on missing, expired,
 * unverified, cancelled, restricted, or inconsistent tenant state.
 */
public interface EntitlementChecker {

    void requireFeatureEnabled(UUID tenantId, String featureCode);

    void requireWithinLimit(UUID tenantId, String entitlementKey, long requestedUnits);

    /**
     * Verifies that the workspace is {@code ACTIVE} and holds a valid, non-expired entitlement-bearing
     * subscription pinned to an {@code ACTIVE} plan (used for workspace-wide capability gates such as
     * initial storefront publication without inventing unseeded plan rows).
     */
    void requireActiveEntitlementAccess(UUID tenantId);

    /**
     * Non-throwing read helper returning {@code true} strictly when the workspace is active, has an
     * effective non-expired subscription on an active plan, and the requested feature row exists with
     * {@code enabled = true}. Never returns {@code true} on missing, restricted, or expired state;
     * still fails closed on context conflict or invalid arguments.
     */
    boolean hasFeatureEnabled(UUID tenantId, String featureCode);

    /**
     * Returns an authoritative diagnostic gate code for merchant read APIs (for example {@code ENFORCED},
     * {@code TENANT_RESTRICTED}, {@code TENANT_SUSPENDED}, {@code SUBSCRIPTION_EXPIRED}, or
     * {@code SUBSCRIPTION_INACTIVE}). Never elevates privileges or bypasses server enforcement.
     */
    String resolveEnforcementGateStatus(UUID tenantId);
}
