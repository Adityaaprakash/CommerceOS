package com.commerceos.catalog.internal.readiness;

import com.commerceos.catalog.domain.ProductPublicationReadiness;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Phase 3A fail-closed publication readiness provider.
 *
 * <p>Product variants, prices, weights, and ClamAV-scanned safe images are implemented in Phase 3B.
 * Production publication fails closed with unavailable readiness until Phase 3B replaces this adapter.
 */
@Component
public class FailClosedProductPublicationReadiness implements ProductPublicationReadiness {

    @Override
    public ReadinessEvidence evaluate(UUID tenantId, UUID productId) {
        return ReadinessEvidence.unavailable();
    }
}
