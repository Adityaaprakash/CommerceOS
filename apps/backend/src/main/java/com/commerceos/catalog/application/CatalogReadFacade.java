package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogAddonDtos.ValidateProductConfigurationCommand;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidatedProductConfiguration;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCategoryRef;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionDetail;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionPage;
import com.commerceos.catalog.application.PublicCatalogModels.PublicFilterableAttribute;
import com.commerceos.catalog.application.PublicCatalogModels.PublicMediaBinary;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductDetail;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductPage;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductQuery;
import com.commerceos.catalog.application.PublicCatalogModels.PublicSearchSuggestion;
import com.commerceos.catalog.domain.DimensionUnit;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductImage;
import com.commerceos.catalog.domain.ProductImageStatus;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.internal.persistence.CollectionJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductImageJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
    private final ProductImageJdbcRepository productImageRepository;
    private final CollectionJdbcRepository collectionRepository;
    private final PublicCatalogService publicCatalogService;
    private final ProductCustomizationService customizationService;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CatalogReadFacade(
            ProductJdbcRepository productRepository,
            ProductVariantJdbcRepository variantRepository,
            ProductImageJdbcRepository productImageRepository,
            CollectionJdbcRepository collectionRepository,
            PublicCatalogService publicCatalogService,
            ProductCustomizationService customizationService,
            TenantTransactionExecutor tenantTxExecutor) {
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.variantRepository = Objects.requireNonNull(variantRepository, "variantRepository must not be null");
        this.productImageRepository =
                Objects.requireNonNull(productImageRepository, "productImageRepository must not be null");
        this.collectionRepository =
                Objects.requireNonNull(collectionRepository, "collectionRepository must not be null");
        this.publicCatalogService =
                Objects.requireNonNull(publicCatalogService, "publicCatalogService must not be null");
        this.customizationService =
                Objects.requireNonNull(customizationService, "customizationService must not be null");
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

    public record VariantLogistics(
            UUID variantId, int weightG, BigDecimal lengthCm, BigDecimal breadthCm, BigDecimal heightCm) {}

    public record VariantSummary(
            UUID variantId,
            UUID productId,
            String productTitle,
            String sku,
            boolean variantActive,
            ProductStatus productStatus) {}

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

    public Map<UUID, VariantSummary> findVariantSummariesByIds(UUID tenantId, List<UUID> variantIds) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (variantIds == null || variantIds.isEmpty()) {
            return Map.of();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Map<UUID, ProductVariantJdbcRepository.VariantMetadataRow> raw =
                    variantRepository.findVariantMetadataMap(tenantId, variantIds);
            Map<UUID, VariantSummary> summaries = new LinkedHashMap<>(raw.size());
            raw.forEach((id, row) -> summaries.put(
                    id,
                    new VariantSummary(
                            row.variantId(),
                            row.productId(),
                            row.productTitle(),
                            row.sku(),
                            row.variantActive(),
                            row.productStatus())));
            return Map.copyOf(summaries);
        });
    }

    public Map<UUID, VariantLogistics> findVariantLogisticsByIds(UUID tenantId, List<UUID> variantIds) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (variantIds == null || variantIds.isEmpty()) {
            return Map.of();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Map<UUID, VariantLogistics> result = new LinkedHashMap<>();
            for (UUID variantId : Set.copyOf(variantIds)) {
                variantRepository
                        .findById(tenantId, variantId)
                        .ifPresent(v -> result.put(
                                variantId,
                                new VariantLogistics(
                                        v.id(),
                                        v.weightG(),
                                        v.dimensions() == null
                                                ? null
                                                : toCm(
                                                        v.dimensions().unit(),
                                                        v.dimensions().length()),
                                        v.dimensions() == null
                                                ? null
                                                : toCm(
                                                        v.dimensions().unit(),
                                                        v.dimensions().width()),
                                        v.dimensions() == null
                                                ? null
                                                : toCm(
                                                        v.dimensions().unit(),
                                                        v.dimensions().height()))));
            }
            return Map.copyOf(result);
        });
    }

    private static BigDecimal toCm(DimensionUnit unit, BigDecimal value) {
        if (value == null || unit == null) {
            return null;
        }
        return switch (unit) {
            case CM -> value.setScale(2, RoundingMode.HALF_UP);
            case MM -> value.divide(BigDecimal.TEN, 2, RoundingMode.HALF_UP);
            case IN -> value.multiply(new BigDecimal("2.54")).setScale(2, RoundingMode.HALF_UP);
        };
    }

    public boolean isProductPublished(UUID tenantId, UUID productId) {
        return findProductSnapshot(tenantId, productId)
                .map(p -> p.status() == ProductStatus.PUBLISHED)
                .orElse(false);
    }

    public PublicProductPage searchPublicProducts(UUID tenantId, PublicProductQuery query) {
        return publicCatalogService.searchPublicProducts(tenantId, query);
    }

    public Optional<PublicProductDetail> findPublicProductBySlug(UUID tenantId, String slug) {
        return publicCatalogService.findPublicProductDetailBySlug(tenantId, slug);
    }

    public PublicCollectionPage listPublicCollections(UUID tenantId, String cursor, Integer limit) {
        return publicCatalogService.listPublicCollections(tenantId, cursor, limit);
    }

    public Optional<PublicCollectionDetail> findPublicCollectionBySlug(
            UUID tenantId, String slug, String cursor, Integer limit) {
        return publicCatalogService.findPublicCollectionBySlug(tenantId, slug, cursor, limit);
    }

    public List<PublicSearchSuggestion> suggestPublicProducts(UUID tenantId, String query, Integer limit) {
        return publicCatalogService.suggestPublicProducts(tenantId, query, limit);
    }

    public List<PublicCategoryRef> listVisibleCategories(UUID tenantId) {
        return publicCatalogService.listVisibleCategories(tenantId);
    }

    public List<PublicFilterableAttribute> listFilterableAttributes(UUID tenantId) {
        return publicCatalogService.listFilterableAttributes(tenantId);
    }

    public Optional<PublicMediaBinary> fetchPublicMediaBinary(UUID tenantId, UUID mediaId) {
        return publicCatalogService.fetchPublicMediaBinary(tenantId, mediaId);
    }

    public record PublishedMediaAssetSummary(
            UUID mediaId, UUID productId, String altText, String contentType, Integer width, Integer height) {}

    /**
     * Checks whether a media asset exists, belongs strictly to {@code tenantId}, is active, and
     * passed ClamAV/derivative publication ({@link ProductImageStatus#PUBLISHED}).
     */
    public boolean isPublishedTenantMedia(UUID tenantId, UUID mediaId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(mediaId, "mediaId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> productImageRepository
                        .findById(tenantId, mediaId)
                        .filter(img -> img.active() && img.status() == ProductImageStatus.PUBLISHED)
                        .isPresent());
    }

    /**
     * Lists tenant-owned published media derivatives safe for reuse in storefront branding and pages.
     */
    public List<PublishedMediaAssetSummary> listPublishedTenantMedia(UUID tenantId, int limit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> productImageRepository.listPublishedActiveByTenant(tenantId, limit).stream()
                        .map(CatalogReadFacade::toPublishedMediaSummary)
                        .toList());
    }

    private static PublishedMediaAssetSummary toPublishedMediaSummary(ProductImage img) {
        return new PublishedMediaAssetSummary(
                img.id(),
                img.productId(),
                img.altText(),
                img.verifiedContentType() != null ? img.verifiedContentType() : img.expectedContentType(),
                img.derivativeWidth(),
                img.derivativeHeight());
    }

    public ValidatedProductConfiguration validateProductConfiguration(ValidateProductConfigurationCommand command) {
        return customizationService.validateConfiguration(command);
    }

    public ValidatedProductConfiguration validateVariantConfiguration(
            UUID tenantId, UUID variantId, List<CatalogAddonDtos.AddonSelectionInput> selections, boolean published) {
        return customizationService.validateVariantConfiguration(tenantId, variantId, selections, published);
    }

    public record ExchangeAddonLine(
            UUID addonId,
            String code,
            String typeName,
            String labelSnapshot,
            String normalizedValue,
            UUID componentVariantId) {}

    public record ExchangeTargetVariantInfo(
            UUID productId,
            UUID variantId,
            String productTitle,
            String productSlug,
            boolean productPublished,
            String taxClassName,
            String hsnCode,
            String sku,
            String optionSignature,
            String currency,
            boolean variantActive,
            long configuredUnitPricePaise,
            String configurationHash,
            List<ExchangeAddonLine> addons) {}

    public ExchangeTargetVariantInfo inspectAndValidateExchangeTarget(
            UUID tenantId,
            UUID variantId,
            String expectedCurrency,
            List<CatalogAddonDtos.AddonSelectionInput> selections) {
        VariantSnapshot variant = findVariantSnapshot(tenantId, variantId)
                .orElseThrow(() -> CommerceOsException.notFound("Target variant was not found."));
        if (!variant.active()) {
            throw CommerceOsException.conflict("Target replacement variant is inactive.");
        }
        if (expectedCurrency != null && !expectedCurrency.equals(variant.currency())) {
            throw CommerceOsException.conflict("Target variant currency does not match original order currency.");
        }
        ProductSnapshot product = findProductSnapshot(tenantId, variant.productId())
                .orElseThrow(() -> CommerceOsException.notFound("Target product was not found."));
        boolean published = product.status() == ProductStatus.PUBLISHED;
        if (!published) {
            throw CommerceOsException.conflict("Target replacement product is not published.");
        }
        ValidatedProductConfiguration config =
                customizationService.validateVariantConfiguration(tenantId, variantId, selections, true);
        List<ExchangeAddonLine> addons = config.selections() == null
                ? List.of()
                : config.selections().stream()
                        .map(sel -> new ExchangeAddonLine(
                                sel.addonId(),
                                sel.code(),
                                sel.type().name(),
                                sel.labelSnapshot(),
                                sel.normalizedValue(),
                                sel.componentVariantId()))
                        .toList();
        return new ExchangeTargetVariantInfo(
                product.id(),
                variant.id(),
                product.title(),
                product.slug(),
                published,
                product.taxClass().name(),
                product.hsnCode(),
                variant.sku(),
                variant.optionSignature(),
                variant.currency(),
                variant.active(),
                config.configuredUnitPrice().amountMinor(),
                config.configurationHash(),
                addons);
    }

    public record VariantConfigurationQuery(UUID variantId, List<CatalogAddonDtos.AddonSelectionInput> selections) {}

    public record ResolvedVariantConfigurationLine(
            UUID variantId,
            boolean valid,
            String reasonCode,
            ProductSnapshot product,
            VariantSnapshot variant,
            ValidatedProductConfiguration configuration) {}

    public List<ResolvedVariantConfigurationLine> resolveConfigurationsBestEffort(
            UUID tenantId, List<VariantConfigurationQuery> queries, boolean requirePublishedProduct) {
        return customizationService.resolveConfigurationsBestEffort(tenantId, queries, requirePublishedProduct).stream()
                .map(entry -> new ResolvedVariantConfigurationLine(
                        entry.variantId(),
                        entry.valid(),
                        entry.reasonCode(),
                        entry.product() != null ? toSnapshot(entry.product()) : null,
                        entry.variant() != null ? toVariantSnapshot(entry.variant()) : null,
                        entry.configuration()))
                .toList();
    }

    public record ResolvedPricingCatalogLine(ProductSnapshot product, ValidatedProductConfiguration configuration) {}

    public List<ResolvedPricingCatalogLine> resolveConfigurationsForPricing(
            UUID tenantId, List<ValidateProductConfigurationCommand> commands) {
        return customizationService.validateConfigurationsBatch(tenantId, commands).stream()
                .map(entry -> new ResolvedPricingCatalogLine(toSnapshot(entry.product()), entry.configuration()))
                .toList();
    }

    public Map<UUID, Set<UUID>> findPublishedCollectionIdsByProductIds(UUID tenantId, List<UUID> productIds) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> collectionRepository.findPublishedCollectionIdsByProductIds(tenantId, productIds));
    }

    public Set<UUID> findExistingNonArchivedProductIds(UUID tenantId, List<UUID> productIds) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (productIds == null || productIds.isEmpty()) {
            return Set.of();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Map<UUID, Product> products = productRepository.findByIds(tenantId, productIds);
            return products.values().stream()
                    .filter(p -> p.status() != ProductStatus.ARCHIVED)
                    .map(Product::id)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        });
    }

    public Set<UUID> findExistingNonArchivedCollectionIds(UUID tenantId, List<UUID> collectionIds) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (collectionIds == null || collectionIds.isEmpty()) {
            return Set.of();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> collectionRepository.findExistingNonArchivedIds(tenantId, collectionIds));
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
