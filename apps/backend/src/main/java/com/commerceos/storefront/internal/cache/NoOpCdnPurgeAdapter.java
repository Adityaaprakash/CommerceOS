package com.commerceos.storefront.internal.cache;

import com.commerceos.storefront.application.StorefrontCdnPurgePort;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Honest no-op CDN purge adapter for local, test, and pre-provisioning environments without an
 * active external CDN contract. Logs structured metadata only; performs zero external HTTP calls.
 */
@Component
public class NoOpCdnPurgeAdapter implements StorefrontCdnPurgePort {

    private static final Logger log = LoggerFactory.getLogger(NoOpCdnPurgeAdapter.class);

    @Override
    public void purgeTenantContent(UUID tenantId, String targetScope, long contentVersion) {
        log.debug(
                "CDN purge skipped (NoOpCdnPurgeAdapter active) [tenantId={}, scope={}, version={}]",
                tenantId,
                targetScope,
                contentVersion);
    }
}
