package com.commerceos.storefront.application;

import com.commerceos.catalog.application.PublicCatalogModels.PublicCategoryRef;
import com.commerceos.catalog.application.PublicCatalogModels.PublicFilterableAttribute;
import com.commerceos.storefront.domain.PageSectionType;
import com.commerceos.storefront.domain.PageSeo;
import com.commerceos.storefront.domain.ThemeSettings;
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
            List<PublicFilterableAttribute> filterableAttributes) {}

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
}
