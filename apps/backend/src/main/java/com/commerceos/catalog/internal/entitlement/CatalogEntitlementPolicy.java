package com.commerceos.catalog.internal.entitlement;

import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.springframework.stereotype.Component;

/**
 * Enforces catalog operational, plan-feature, and atomic usage-quota policies across products, SKUs,
 * add-ons, and product media storage.
 */
@Component
public class CatalogEntitlementPolicy {

    public static final String ENTITLEMENT_MAX_PRODUCTS = "max_products";
    public static final String ENTITLEMENT_MAX_SKUS = "max_skus";
    public static final String ENTITLEMENT_MAX_STORAGE_MB = "max_storage_mb";
    public static final String ENTITLEMENT_FEATURE_ADDONS_ENABLED = "feature_addons_enabled";

    private static final long BYTES_PER_MIB = 1_048_576L;

    private final EntitlementChecker entitlementChecker;
    private final UsageQuotaPort usageQuotaPort;

    public CatalogEntitlementPolicy(EntitlementChecker entitlementChecker, UsageQuotaPort usageQuotaPort) {
        this.entitlementChecker = Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null");
        this.usageQuotaPort = Objects.requireNonNull(usageQuotaPort, "usageQuotaPort must not be null");
    }

    public void checkProductCreationAllowed(UUID tenantId, TenantStatus tenantStatus) {
        requireActiveTenant(tenantId, tenantStatus, "New product creation");
        usageQuotaPort.reserveUnits(tenantId, QuotaResource.PRODUCTS, 1L);
    }

    public void prepareProductArchiveQuotaLocks(
            UUID tenantId, boolean wasNonArchived, LongSupplier archiveAndCountDeactivatedSkusSupplier) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(
                archiveAndCountDeactivatedSkusSupplier, "archiveAndCountDeactivatedSkusSupplier must not be null");
        // Acquire usage_counters in canonical ASC order ('max_products' then 'max_skus') BEFORE locking products.
        long deactivatedSkus = usageQuotaPort.releaseUnits(tenantId, QuotaResource.PRODUCTS, wasNonArchived ? 1L : 0L);
        // Delegate inside SKU lock using sync/release pattern: lock SKUs counter first, then archive product+variants.
        long deactivatedCount = archiveAndCountDeactivatedSkusSupplier.getAsLong();
        if (deactivatedCount > 0L) {
            usageQuotaPort.releaseUnits(tenantId, QuotaResource.SKUS, deactivatedCount);
        }
    }

    public void reserveProductAndSkuReleaseForArchive(UUID tenantId, int activeSkuCountToDeactivate) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        // Canonical ASC order: max_products < max_skus.
        usageQuotaPort.releaseUnits(tenantId, QuotaResource.PRODUCTS, 1L);
        if (activeSkuCountToDeactivate > 0) {
            usageQuotaPort.releaseUnits(tenantId, QuotaResource.SKUS, activeSkuCountToDeactivate);
        }
    }

    public void lockArchiveCountersBeforeDomain(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        // Acquires usage_counters('max_products') then usage_counters('max_skus') via 0-unit release lock.
        usageQuotaPort.releaseUnits(tenantId, QuotaResource.PRODUCTS, 0L);
        usageQuotaPort.releaseUnits(tenantId, QuotaResource.SKUS, 0L);
    }

    public void checkAddonCreationAllowed(UUID tenantId, TenantStatus tenantStatus, boolean initialActive) {
        requireActiveTenant(tenantId, tenantStatus, "Add-on definition creation");
        if (initialActive) {
            usageQuotaPort.reserveUnits(tenantId, QuotaResource.ADDONS, 1L);
        } else {
            entitlementChecker.requireActiveEntitlementAccess(tenantId);
            if (!entitlementChecker.hasFeatureEnabled(tenantId, ENTITLEMENT_FEATURE_ADDONS_ENABLED)) {
                entitlementChecker.requireFeatureEnabled(tenantId, ENTITLEMENT_FEATURE_ADDONS_ENABLED);
            }
        }
    }

    public void lockAddonCounterBeforeDomain(UUID tenantId) {
        usageQuotaPort.releaseUnits(tenantId, QuotaResource.ADDONS, 0L);
    }

    public void handleAddonActivationTransition(
            UUID tenantId, TenantStatus tenantStatus, boolean wasActive, boolean nextActive) {
        if (!wasActive && nextActive) {
            requireActiveTenant(tenantId, tenantStatus, "Add-on activation");
            usageQuotaPort.reserveUnits(tenantId, QuotaResource.ADDONS, 1L);
        } else if (wasActive && !nextActive) {
            usageQuotaPort.releaseUnits(tenantId, QuotaResource.ADDONS, 1L);
        }
    }

    public void checkSkuCreationAllowed(UUID tenantId, TenantStatus tenantStatus, boolean initialActive) {
        requireActiveTenant(tenantId, tenantStatus, "New SKU variant creation");
        if (initialActive) {
            usageQuotaPort.reserveUnits(tenantId, QuotaResource.SKUS, 1L);
        } else {
            entitlementChecker.requireActiveEntitlementAccess(tenantId);
        }
    }

    public void lockSkuCounterBeforeDomain(UUID tenantId) {
        usageQuotaPort.releaseUnits(tenantId, QuotaResource.SKUS, 0L);
    }

    public void handleSkuActivationTransition(
            UUID tenantId,
            TenantStatus tenantStatus,
            boolean productNonArchived,
            boolean wasActive,
            boolean nextActive) {
        if (!productNonArchived) {
            return;
        }
        if (!wasActive && nextActive) {
            requireActiveTenant(tenantId, tenantStatus, "SKU variant activation");
            usageQuotaPort.reserveUnits(tenantId, QuotaResource.SKUS, 1L);
        } else if (wasActive && !nextActive) {
            usageQuotaPort.releaseUnits(tenantId, QuotaResource.SKUS, 1L);
        }
    }

    public void reserveMediaUploadBytes(
            UUID tenantId,
            TenantStatus tenantStatus,
            long expectedSizeBytes,
            LongSupplier expireAndSumActiveBytesSupplier) {
        requireActiveTenant(tenantId, tenantStatus, "Media upload initiation");
        usageQuotaPort.reserveStorageBytes(tenantId, expectedSizeBytes, expireAndSumActiveBytesSupplier);
    }

    public void lockStorageCounterBeforeDomain(UUID tenantId) {
        usageQuotaPort.reconcileStorageBytes(tenantId, 0L, false);
    }

    public void reconcileMediaStorageBytes(UUID tenantId, long signedDeltaBytes, boolean enforceLimitIfPositive) {
        usageQuotaPort.reconcileStorageBytes(tenantId, signedDeltaBytes, enforceLimitIfPositive);
    }

    public long reapExpiredMediaStorage(UUID tenantId, LongSupplier expireAndSumActiveBytesSupplier) {
        return usageQuotaPort.reapStorageBytes(tenantId, expireAndSumActiveBytesSupplier);
    }

    public void checkMediaUploadAllowed(UUID tenantId, TenantStatus tenantStatus, long expectedSizeBytes) {
        requireActiveTenant(tenantId, tenantStatus, "Media upload initiation");
        long requestedMb = Math.max(1L, (expectedSizeBytes + BYTES_PER_MIB - 1L) / BYTES_PER_MIB);
        entitlementChecker.requireWithinLimit(tenantId, ENTITLEMENT_MAX_STORAGE_MB, requestedMb);
    }

    private static void requireActiveTenant(UUID tenantId, TenantStatus tenantStatus, String operation) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(tenantStatus, "tenantStatus must not be null");
        if (tenantStatus == TenantStatus.RESTRICTED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANT_RESTRICTED, operation + " is blocked while tenant workspace is RESTRICTED.");
        }
        if (tenantStatus != TenantStatus.ACTIVE) {
            throw CommerceOsException.forbidden(
                    operation + " is blocked when tenant workspace status is " + tenantStatus.name() + ".");
        }
    }
}
