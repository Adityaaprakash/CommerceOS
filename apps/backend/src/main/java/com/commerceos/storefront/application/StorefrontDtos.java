package com.commerceos.storefront.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.application.CatalogAddonDtos.NormalizedAddonSelection;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCategoryRef;
import com.commerceos.catalog.application.PublicCatalogModels.PublicFilterableAttribute;
import com.commerceos.storefront.domain.PageSectionType;
import com.commerceos.storefront.domain.PageSeo;
import com.commerceos.storefront.domain.ThemeSettings;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Public anonymous storefront API response contracts.
 */
public final class StorefrontDtos {

    private StorefrontDtos() {}

    public record StorefrontMerchantInfo(
            String slug,
            String displayName,
            String legalName,
            String supportEmail,
            String supportPhone,
            String grievanceOfficerName,
            String grievanceOfficerContact) {}

    public record StorefrontThemeResponse(
            UUID id, String presetCode, long revision, ThemeSettings settings, Instant publishedAt) {}

    public record StorefrontConfigResponse(
            StorefrontMerchantInfo merchant,
            StorefrontThemeResponse theme,
            List<String> publishedPageSlugs,
            List<PublicCategoryRef> categories,
            List<PublicFilterableAttribute> filterableAttributes,

            @io.swagger.v3.oas.annotations.media.Schema(
                    description = "Whether the storefront footer displays the Powered by CommerceOS platform badge.",
                    requiredMode = io.swagger.v3.oas.annotations.media.Schema.RequiredMode.NOT_REQUIRED)
            Boolean showPlatformBadge) {}

    public record StorefrontSectionResponse(
            UUID id, PageSectionType type, int position, Map<String, Object> props, int schemaVersion) {}

    public record StorefrontPageResponse(
            UUID id,
            String slug,
            String title,
            PageSeo seo,
            String bodyText,
            Instant publishedAt,
            List<StorefrontSectionResponse> sections) {}

    @Schema(description = "Non-mutating storefront product configuration validation and price-preview request.")
    public record StorefrontConfigurationPreviewRequest(
            @NotNull(message = "variantId is required.") UUID variantId,

            @Min(value = 1, message = "quantity must be at least 1.")
            @Max(value = 50, message = "quantity must not exceed 50.")
            Integer quantity,

            @Size(max = 20, message = "At most 20 add-on selections are permitted.")
            List<@Valid AddonSelectionInput> selections) {}

    @Schema(description = "Authoritative server-validated configuration summary and minor-unit price breakdown.")
    public record StorefrontConfigurationPreviewResponse(
            UUID productId,
            UUID variantId,
            String sku,
            int quantity,
            String currency,
            long baseUnitPricePaise,
            long addonUnitDeltaPaise,
            long configuredUnitPricePaise,
            long lineSubtotalPaise,
            boolean inStock,
            String configurationHash,
            List<NormalizedAddonSelection> selections) {}
}
