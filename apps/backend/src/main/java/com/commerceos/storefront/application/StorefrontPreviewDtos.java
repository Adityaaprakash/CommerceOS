package com.commerceos.storefront.application;

import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionSummary;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductCard;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontConfigResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontPageResponse;
import com.commerceos.storefront.domain.PageStatus;
import com.commerceos.storefront.domain.ThemeStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Contracts for cryptographically signed, short-lived, read-only storefront draft preview tokens
 * and private preview snapshot resolution.
 */
public final class StorefrontPreviewDtos {

    private StorefrontPreviewDtos() {}

    public enum PreviewTarget {
        THEME,
        PAGE
    }

    @Schema(description = "Issue a short-lived signed preview token scoped to the active saved draft snapshot.")
    public record IssuePreviewTokenRequest(PreviewTarget target, String pageSlug) {}

    @Schema(description = "Signed read-only draft preview capability metadata. Multi-read within token TTL.")
    public record IssuedPreviewTokenResponse(
            UUID previewId,
            UUID tenantId,
            String host,
            String previewUrl,
            String token,
            Instant expiresAt,
            String replayPolicy,
            PreviewTarget target,
            UUID themeRevisionId,
            long themeVersion,
            ThemeStatus themeKind,
            String pageSlug,
            UUID pageId,
            PageStatus pageKind) {}

    @Schema(description = "Non-cacheable private draft preview snapshot resolved strictly from a verified token.")
    public record StorefrontPreviewSnapshotResponse(
            UUID previewId,
            UUID tenantId,
            String host,
            boolean storefrontPublished,
            PreviewTarget target,
            UUID themeRevisionId,
            long themeVersion,
            long themeRevision,
            ThemeStatus themeKind,
            String pageSlug,
            UUID pageId,
            PageStatus pageKind,
            Instant expiresAt,
            String replayPolicy,
            StorefrontConfigResponse config,
            StorefrontPageResponse homePage,
            StorefrontPageResponse targetPage,
            List<PublicCollectionSummary> featuredCollections,
            List<PublicProductCard> featuredProducts) {}
}
