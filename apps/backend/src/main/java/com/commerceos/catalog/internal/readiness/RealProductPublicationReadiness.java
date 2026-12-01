package com.commerceos.catalog.internal.readiness;

import com.commerceos.catalog.domain.ProductImage;
import com.commerceos.catalog.domain.ProductPublicationReadiness;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.domain.VariantInputPolicy;
import com.commerceos.catalog.internal.persistence.ProductImageJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.shared.money.Money;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Real Phase 3B publication readiness evaluator backed by tenant-scoped {@code product_variants}
 * and ClamAV-verified, sanitized {@code product_images} rows locked in canonical lock order.
 */
@Component
public class RealProductPublicationReadiness implements ProductPublicationReadiness {

    private final ProductVariantJdbcRepository variantRepository;
    private final ProductImageJdbcRepository imageRepository;

    public RealProductPublicationReadiness(
            ProductVariantJdbcRepository variantRepository, ProductImageJdbcRepository imageRepository) {
        this.variantRepository = Objects.requireNonNull(variantRepository, "variantRepository must not be null");
        this.imageRepository = Objects.requireNonNull(imageRepository, "imageRepository must not be null");
    }

    @Override
    public ReadinessEvidence evaluate(UUID tenantId, UUID productId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(productId, "productId must not be null");

        List<ProductVariant> variants = variantRepository.lockForShareByProductId(tenantId, productId);
        List<ProductImage> images = imageRepository.lockForShareByProductId(tenantId, productId);

        List<ProductVariant> activeVariants =
                variants.stream().filter(ProductVariant::active).toList();
        boolean hasActiveVariant = !activeVariants.isEmpty();
        boolean allActiveVariantsHaveValidNonnegativePrice =
                hasActiveVariant && activeVariants.stream().allMatch(RealProductPublicationReadiness::hasValidPrice);
        boolean allActiveVariantsHavePositiveWeight = hasActiveVariant
                && activeVariants.stream()
                        .allMatch(v -> v.weightG() > 0 && v.weightG() <= VariantInputPolicy.MAX_WEIGHT_G);
        boolean hasApprovedSafeImageWithAltText = images.stream().anyMatch(ProductImage::isPublishedReady);

        return new ReadinessEvidence(
                hasActiveVariant,
                allActiveVariantsHaveValidNonnegativePrice,
                allActiveVariantsHavePositiveWeight,
                hasApprovedSafeImageWithAltText);
    }

    private static boolean hasValidPrice(ProductVariant variant) {
        if (variant.pricePaise() < 0L || variant.pricePaise() > VariantInputPolicy.MAX_SAFE_JS_PAISE) {
            return false;
        }
        if (!Money.INR.equals(variant.currency())) {
            return false;
        }
        if (variant.compareAtPaise() != null) {
            return variant.compareAtPaise() >= variant.pricePaise()
                    && variant.compareAtPaise() <= VariantInputPolicy.MAX_SAFE_JS_PAISE;
        }
        return true;
    }
}
