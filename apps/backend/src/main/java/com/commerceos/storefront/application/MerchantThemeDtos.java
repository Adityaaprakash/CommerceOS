package com.commerceos.storefront.application;

import com.commerceos.catalog.application.CatalogReadFacade.PublishedMediaAssetSummary;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.storefront.domain.ThemeContrastPolicy.ContrastCheckResult;
import com.commerceos.storefront.domain.ThemeSettings;
import com.commerceos.storefront.domain.ThemeStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Merchant-authenticated storefront theme draft and contrast-validation contracts.
 * Private draft revisions are never returned by anonymous {@code /api/v1/storefront/**} endpoints.
 */
public final class MerchantThemeDtos {

    private MerchantThemeDtos() {}

    public record MerchantThemeRevisionView(
            UUID id,
            String presetCode,
            long revision,
            int schemaVersion,
            ThemeStatus status,
            ThemeSettings settings,
            UUID basedOnThemeId,
            UUID createdByUserId,
            UUID updatedByUserId,
            Instant publishedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Authoritative tenant theme state with separate published snapshot and editable draft.")
    public record MerchantThemeStateResponse(
            UUID tenantId,
            MerchantThemeRevisionView published,
            MerchantThemeRevisionView draft,
            boolean hasUnpublishedChanges,
            String resolvedAccentInkHex,
            List<ContrastCheckResult> contrastChecks,
            List<String> allowedPresetCodes,
            List<String> allowedFontPresets,
            List<String> allowedLayoutPresets) {}

    @Schema(description = "Save or create the tenant's single editable DRAFT theme revision.")
    public record SaveThemeDraftRequest(
            @NotBlank(message = "presetCode is required.") String presetCode,

            @NotNull(message = "settings is required.") @Valid
            ThemeSettings settings) {}

    @Schema(description = "Result of non-mutating theme schema, media, and WCAG 2.2 AA contrast validation.")
    public record ThemeDraftValidationResponse(
            boolean valid,
            String resolvedAccentInkHex,
            List<ContrastCheckResult> contrastChecks,
            List<FieldViolation> violations) {}

    public record MerchantThemeMediaListResponse(List<PublishedMediaAssetSummary> items) {}
}
