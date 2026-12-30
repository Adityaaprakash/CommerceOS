package com.commerceos.storefront.application;

import com.commerceos.storefront.domain.PageSectionType;
import com.commerceos.storefront.domain.PageSeo;
import com.commerceos.storefront.domain.PageStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Merchant-authenticated storefront page draft authoring contracts.
 * Private draft revisions are never returned by anonymous {@code /api/v1/storefront/**} endpoints.
 */
public final class MerchantPageDtos {

    private MerchantPageDtos() {}

    public record MerchantPageSectionInput(PageSectionType type, Map<String, Object> props, Integer schemaVersion) {}

    public record MerchantPageSectionView(
            UUID id, PageSectionType type, int position, Map<String, Object> props, int schemaVersion) {}

    public record MerchantPageRevisionView(
            UUID id,
            String slug,
            UUID revisionId,
            UUID basedOnPageId,
            String title,
            PageSeo seo,
            String bodyText,
            PageStatus status,
            UUID createdByUserId,
            UUID updatedByUserId,
            Instant publishedAt,
            long version,
            Instant createdAt,
            Instant updatedAt,
            List<MerchantPageSectionView> sections) {}

    public record MerchantPageSummaryView(
            String slug,
            String title,
            PageStatus effectiveStatus,
            boolean hasPublished,
            boolean hasDraft,
            boolean hasUnpublishedChanges,
            boolean slugLocked,
            long draftVersion,
            Instant updatedAt) {}

    @Schema(description = "List of storefront pages combining published snapshots with active private drafts.")
    public record MerchantPageListResponse(
            UUID tenantId,
            List<MerchantPageSummaryView> items,
            List<String> allowedSectionTypes,
            List<String> reservedSlugs) {}

    @Schema(description = "Full storefront page state separating immutable published snapshot from editable draft.")
    public record MerchantPageDetailResponse(
            UUID tenantId,
            String slug,
            boolean slugLocked,
            boolean hasUnpublishedChanges,
            MerchantPageRevisionView published,
            MerchantPageRevisionView draft,
            List<String> allowedSectionTypes,
            List<String> reservedSlugs) {}

    @Schema(description = "Create a brand-new private DRAFT storefront page using a non-reserved unique slug.")
    public record CreateDraftPageRequest(
            @NotBlank(message = "slug is required.") String slug,
            @NotBlank(message = "title is required.") String title,
            PageSeo seo,
            String bodyText,
            List<MerchantPageSectionInput> sections) {}

    @Schema(description = "Create (If-Match: \"0\") or update a private DRAFT revision for an existing page slug.")
    public record SavePageDraftRequest(
            @NotBlank(message = "title is required.") String title,
            PageSeo seo,
            String bodyText,
            List<MerchantPageSectionInput> sections) {}
}
