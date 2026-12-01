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

    private final EntitlementChecker entitlementChecker;

    public CatalogEntitlementPolicy(EntitlementChecker entitlementChecker) {
        this.entitlementChecker = Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null");
    }

    public void checkProductCreationAllowed(UUID tenantId, TenantStatus tenantStatus) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(tenantStatus, "tenantStatus must not be null");
        if (tenantStatus != TenantStatus.ACTIVE) {
            throw CommerceOsException.forbidden(
                    "New product creation is blocked when tenant workspace status is " + tenantStatus.name() + ".");
        }
        entitlementChecker.requireWithinLimit(tenantId, ENTITLEMENT_MAX_PRODUCTS, 1L);
    }
}
