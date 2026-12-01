package com.commerceos.catalog.domain;

import java.util.UUID;

/**
 * SPI boundary for Phase 3B variant, pricing, weight, and ClamAV-scanned safe media readiness
 * required by {@link ProductPublicationValidator} under BR-CAT-01.
 *
 * <p>In Phase 3A, production defaults fail closed with {@link ReadinessEvidence#unavailable()}
 * until Phase 3B implements {@code product_variants} and {@code product_images}.
 */
public interface ProductPublicationReadiness {

    ReadinessEvidence evaluate(UUID tenantId, UUID productId);

    record ReadinessEvidence(
            boolean hasActiveVariant,
            boolean allActiveVariantsHaveValidNonnegativePrice,
            boolean allActiveVariantsHavePositiveWeight,
            boolean hasApprovedSafeImageWithAltText) {

        public static ReadinessEvidence unavailable() {
            return new ReadinessEvidence(false, false, false, false);
        }

        public static ReadinessEvidence ready() {
            return new ReadinessEvidence(true, true, true, true);
        }
    }
}
