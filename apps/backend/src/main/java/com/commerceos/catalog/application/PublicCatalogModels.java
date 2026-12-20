package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogDtos.ResolvedSizeGuideDto;
import com.commerceos.catalog.application.CatalogVariantDtos.PackageDimensionsDto;
import com.commerceos.catalog.application.CatalogVariantDtos.VariantOptionResponse;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.TextCharacterClass;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Narrow public catalog projections exported from {@code catalog :: application}
 * without exposing persistence entities, storage keys, or internal merchant metadata.
 */
public final class PublicCatalogModels {

    private PublicCatalogModels() {}

    public enum CatalogSortMode {
        NEWEST,
        RELEVANCE,
        PRICE_ASC,
        PRICE_DESC
    }

    public record PublicProductQuery(
            String query,
            String categorySlug,
            String collectionSlug,
            List<String> attributeFilters,
            Long minPricePaise,
            Long maxPricePaise,
            CatalogSortMode sort,
            String cursor,
            Integer limit,
            String availability,
            Boolean inStock) {}

    public record PublicMediaSummary(
            UUID mediaId,
            UUID variantId,
            String url,
            String altText,
            String contentType,
            int width,
            int height,
            int sortOrder) {}

    public record PublicCategoryRef(UUID id, UUID parentId, String slug, String title, int sortOrder, int depth) {}

    public record PublicAttributeTag(
            String attributeCode, String attributeLabel, String valueCode, String valueLabel) {}

    public record PublicFilterableValue(String code, String label, int sortOrder) {}

    public record PublicFilterableAttribute(
            String code, String label, String type, boolean variantAxis, List<PublicFilterableValue> values) {}

    public record PublicProductCard(
            UUID id,
            String slug,
            String title,
            String description,
            boolean codAllowed,
            long minPricePaise,
            long maxPricePaise,
            Long compareAtPaise,
            String currency,
            PublicMediaSummary primaryImage,
            List<PublicCategoryRef> categories,
            List<PublicAttributeTag> attributes,
            Instant publishedAt) {}

    public record PublicProductPage(List<PublicProductCard> items, String nextCursor, boolean hasMore) {}

    public record PublicVariantDetail(
            UUID id,
            String sku,
            String optionSignature,
            long pricePaise,
            Long compareAtPaise,
            String currency,
            int weightG,
            PackageDimensionsDto dimensions,
            List<VariantOptionResponse> options,
            Boolean inStock) {

        public PublicVariantDetail(
                UUID id,
                String sku,
                String optionSignature,
                long pricePaise,
                Long compareAtPaise,
                String currency,
                int weightG,
                PackageDimensionsDto dimensions,
                List<VariantOptionResponse> options) {
            this(id, sku, optionSignature, pricePaise, compareAtPaise, currency, weightG, dimensions, options, null);
        }
    }

    public record PublicAddonConstraints(
            boolean required,
            Integer minGraphemes,
            Integer maxGraphemes,
            TextCharacterClass characterClass,
            boolean uppercaseFold,
            Integer minDigits,
            Integer maxDigits) {}

    public record PublicProductAddon(
            UUID addonId,
            String code,
            AddonType type,
            String label,
            long pricePaise,
            String currency,
            PublicAddonConstraints constraints,
            UUID componentVariantId,
            String componentSku) {}

    public record PublicProductDetail(
            UUID id,
            String slug,
            String title,
            String description,
            String countryOfOrigin,
            boolean codAllowed,
            long minPricePaise,
            long maxPricePaise,
            Long compareAtPaise,
            String currency,
            ResolvedSizeGuideDto sizeGuide,
            List<PublicVariantDetail> variants,
            List<PublicMediaSummary> images,
            List<PublicCategoryRef> categories,
            List<PublicAttributeTag> attributes,
            List<PublicProductAddon> addons,
            Instant publishedAt) {}

    public record PublicCollectionSummary(
            UUID id, String slug, String title, String description, long revision, Instant publishedAt) {}

    public record PublicCollectionPage(List<PublicCollectionSummary> items, String nextCursor, boolean hasMore) {}

    public record PublicCollectionDetail(
            UUID id,
            String slug,
            String title,
            String description,
            long revision,
            Instant publishedAt,
            List<PublicProductCard> products,
            String nextCursor,
            boolean hasMore) {}

    public record PublicSearchSuggestion(
            UUID productId,
            String slug,
            String title,
            String matchedSku,
            String suggestionType,
            long minPricePaise,
            String currency,
            PublicMediaSummary primaryImage) {}

    public record PublicMediaBinary(UUID mediaId, String contentType, byte[] bytes) {}
}
