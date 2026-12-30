package com.commerceos.storefront.application;

import java.util.UUID;

/**
 * Provider-neutral boundary for purging edge/CDN cached storefront content after a committed
 * publish or rollback. Local and unconfigured environments use {@code NoOpCdnPurgeAdapter} and
 * do not claim live production CDN invalidation.
 */
public interface StorefrontCdnPurgePort {

    void purgeTenantContent(UUID tenantId, String targetScope, long contentVersion);
}
