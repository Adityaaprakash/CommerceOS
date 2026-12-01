package com.commerceos.catalog.application;

import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Narrow public read facade exported by {@code catalog} for downstream modules
 * (inventory, orders, fulfilment, checkout, storefront) without exposing persistence internals.
 */
@Service
public class CatalogReadFacade {

    private final ProductJdbcRepository productRepository;
    private final ProductVariantJdbcRepository variantRepository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CatalogReadFacade(
            ProductJdbcRepository productRepository,
            ProductVariantJdbcRepository variantRepository,
            TenantTransactionExecutor tenantTxExecutor) {
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.variantRepository = Objects.requireNonNull(variantRepository, "variantRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record ProductSnapshot(
            UUID id,
            UUID tenantId,
            String title,
            String slug,
            ProductStatus status,
            ProductTaxClass taxClass,
            String hsnCode,
            String countryOfOrigin,
            boolean codAllowed) {}

    public record VariantSnapshot(
            UUID id,
            UUID tenantId,
            UUID productId,
            String sku,
            String optionSignature,
            long pricePaise,
            String currency,
            boolean active,
            int weightG) {}

    public Optional<ProductSnapshot> findProductSnapshot(UUID tenantId, UUID productId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(productId, "productId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> productRepository.findById(tenantId, productId).map(CatalogReadFacade::toSnapshot));
    }

    public Optional<VariantSnapshot> findVariantSnapshot(UUID tenantId, UUID variantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> variantRepository.findById(tenantId, variantId).map(CatalogReadFacade::toVariantSnapshot));
    }

    public boolean isProductPublished(UUID tenantId, UUID productId) {
        return findProductSnapshot(tenantId, productId)
                .map(p -> p.status() == ProductStatus.PUBLISHED)
                .orElse(false);
    }

    private static ProductSnapshot toSnapshot(Product p) {
        return new ProductSnapshot(
                p.id(),
                p.tenantId(),
                p.title(),
                p.slug(),
                p.status(),
                p.taxClass(),
                p.hsnCode(),
                p.countryOfOrigin(),
                p.codAllowed());
    }

    private static VariantSnapshot toVariantSnapshot(ProductVariant v) {
        return new VariantSnapshot(
                v.id(),
                v.tenantId(),
                v.productId(),
                v.sku(),
                v.optionSignature(),
                v.pricePaise(),
                v.currency(),
                v.active(),
                v.weightG());
    }
}
