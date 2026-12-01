package com.commerceos.catalog.internal.entitlement;

import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Catalog entitlement boundary integrating BR-SAAS-02 and BR-SAAS-03 with {@link EntitlementChecker}.
 *
 * <p>Delegates quota verification to {@link EntitlementChecker#requireWithinLimit(UUID, String, long)}
 * using the canonical {@code max_products} entitlement key from {@code V006__plans_entitlements_seed.sql}.
 */
@Component
public class CatalogEntitlementPolicy {

    public static final String ENTITLEMENT_MAX_PRODUCTS = "max_products";
    public static final String ENTITLEMENT_MAX_SKUS = "max_skus";
    public static final String ENTITLEMENT_MAX_STORAGE_MB = "max_storage_mb";
    public static final String ENTITLEMENT_FEATURE_ADDONS_ENABLED = "feature_addons_enabled";

    private static final long BYTES_PER_MIB = 1_048_576L;

    private final EntitlementChecker entitlementChecker;

    public CatalogEntitlementPolicy(EntitlementChecker entitlementChecker) {
        this.entitlementChecker = Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null");
    }

    public void checkProductCreationAllowed(UUID tenantId, TenantStatus tenantStatus) {
        requireActiveTenant(tenantId, tenantStatus, "New product creation");
        entitlementChecker.requireWithinLimit(tenantId, ENTITLEMENT_MAX_PRODUCTS, 1L);
    }

    public void checkAddonCreationAllowed(UUID tenantId, TenantStatus tenantStatus) {
        requireActiveTenant(tenantId, tenantStatus, "Add-on definition creation");
        entitlementChecker.requireFeatureEnabled(tenantId, ENTITLEMENT_FEATURE_ADDONS_ENABLED);
    }

    public void checkSkuCreationAllowed(UUID tenantId, TenantStatus tenantStatus) {
        requireActiveTenant(tenantId, tenantStatus, "New SKU variant creation");
        entitlementChecker.requireWithinLimit(tenantId, ENTITLEMENT_MAX_SKUS, 1L);
    }

    public void checkMediaUploadAllowed(UUID tenantId, TenantStatus tenantStatus, long expectedSizeBytes) {
        requireActiveTenant(tenantId, tenantStatus, "Media upload initiation");
        long requestedMb = Math.max(1L, (expectedSizeBytes + BYTES_PER_MIB - 1L) / BYTES_PER_MIB);
        entitlementChecker.requireWithinLimit(tenantId, ENTITLEMENT_MAX_STORAGE_MB, requestedMb);
    }

    private static void requireActiveTenant(UUID tenantId, TenantStatus tenantStatus, String operation) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(tenantStatus, "tenantStatus must not be null");
        if (tenantStatus != TenantStatus.ACTIVE) {
            throw CommerceOsException.forbidden(
                    operation + " is blocked when tenant workspace status is " + tenantStatus.name() + ".");
        }
    }
}
