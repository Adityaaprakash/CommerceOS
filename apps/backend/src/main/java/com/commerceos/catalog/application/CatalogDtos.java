package com.commerceos.catalog.application;

import com.commerceos.catalog.domain.MeasurementUnit;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductTaxClass;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * OpenAPI 3.1 request and response DTOs for merchant catalog and size-guide endpoints.
 */
public final class CatalogDtos {

    private CatalogDtos() {}

    @Schema(description = "Measurement column definition in a size-guide table.")
    public record MeasurementColumnDto(
            @NotBlank(message = "Column key is required.")
            @Size(max = 40, message = "Column key must not exceed 40 characters.")
            String key,

            @NotBlank(message = "Column label is required.")
            @Size(max = 80, message = "Column label must not exceed 80 characters.")
            String label) {}

    @Schema(description = "Single size row mapping column keys to finite decimal measurements.")
    public record MeasurementRowDto(
            @NotBlank(message = "Row label is required.")
            @Size(max = 60, message = "Row label must not exceed 60 characters.")
            String label,

            @NotNull(message = "Row measurement values are required.")
            Map<String, BigDecimal> values) {}

    @Schema(description = "Domain-neutral tabular measurement definition.")
    public record SizeGuideMeasurementsDto(
            @NotEmpty(message = "At least one measurement column is required.")
            @Size(max = 20, message = "At most 20 measurement columns are supported.")
            List<@Valid MeasurementColumnDto> columns,

            @NotEmpty(message = "At least one measurement row is required.")
            @Size(max = 50, message = "At most 50 measurement rows are supported.")
            List<@Valid MeasurementRowDto> rows) {}

    @Schema(description = "Product-specific size-guide override replacing whole sections deterministically.")
    public record SizeGuideOverrideDto(
            MeasurementUnit unitDefault,
            @Valid SizeGuideMeasurementsDto measurements,

            @Size(max = 1000, message = "Fit notes must not exceed 1000 characters.")
            String fitNotes) {}

    @Schema(description = "Deterministically resolved size guide combining template defaults and product override.")
    public record ResolvedSizeGuideDto(
            MeasurementUnit unitDefault, SizeGuideMeasurementsDto measurements, String fitNotes) {}

    @Schema(description = "Request to create a reusable tenant-scoped size-guide template.")
    public record CreateSizeGuideRequest(
            @NotBlank(message = "Size guide code is required.")
            @Size(min = 2, max = 64, message = "Size guide code must be between 2 and 64 characters.")
            String code,

            @NotBlank(message = "Size guide title is required.")
            @Size(max = 160, message = "Size guide title must not exceed 160 characters.")
            String title,

            @NotNull(message = "Default measurement unit is required.")
            MeasurementUnit unitDefault,

            @NotNull(message = "Measurements table is required.") @Valid
            SizeGuideMeasurementsDto measurements,

            @Size(max = 1000, message = "Fit notes must not exceed 1000 characters.")
            String fitNotes,

            Boolean active) {}

    @Schema(description = "Partial update request for a tenant-scoped size-guide template (requires If-Match).")
    public record UpdateSizeGuideRequest(
            @Size(min = 2, max = 64, message = "Size guide code must be between 2 and 64 characters.")
            String code,

            @Size(max = 160, message = "Size guide title must not exceed 160 characters.")
            String title,

            MeasurementUnit unitDefault,
            @Valid SizeGuideMeasurementsDto measurements,

            @Size(max = 1000, message = "Fit notes must not exceed 1000 characters.")
            String fitNotes,

            Boolean active,
            Boolean clearFitNotes) {}

    @Schema(description = "Tenant-scoped size-guide template representation.")
    public record SizeGuideResponse(
            UUID id,
            String code,
            String title,
            MeasurementUnit unitDefault,
            SizeGuideMeasurementsDto measurements,
            String fitNotes,
            boolean active,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset-paginated list of tenant-scoped size guides.")
    public record SizeGuidePageResponse(List<SizeGuideResponse> items, String nextCursor, boolean hasMore) {}

    @Schema(description = "Request to create a new product in DRAFT status.")
    public record CreateProductRequest(
            @NotBlank(message = "Product title is required.")
            @Size(max = 200, message = "Product title must not exceed 200 characters.")
            String title,

            @NotBlank(message = "Product slug is required.")
            @Size(min = 2, max = 160, message = "Product slug must be between 2 and 160 characters.")
            String slug,

            @Size(max = 10000, message = "Product description must not exceed 10000 characters.")
            String description,

            ProductTaxClass taxClass,

            @Size(max = 8, message = "HSN code must not exceed 8 digits.")
            String hsnCode,

            @Size(min = 2, max = 2, message = "Country of origin must be an ISO 3166-1 alpha-2 code.")
            String countryOfOrigin,

            Boolean codAllowed,
            UUID sizeGuideId,
            @Valid SizeGuideOverrideDto sizeGuideOverride) {}

    @Schema(
            description =
                    "Partial update request for a product (requires If-Match; status transitions use explicit endpoints).")
    public record UpdateProductRequest(
            @Size(max = 200, message = "Product title must not exceed 200 characters.")
            String title,

            @Size(min = 2, max = 160, message = "Product slug must be between 2 and 160 characters.")
            String slug,

            @Size(max = 10000, message = "Product description must not exceed 10000 characters.")
            String description,

            ProductTaxClass taxClass,

            @Size(max = 8, message = "HSN code must not exceed 8 digits.")
            String hsnCode,

            @Size(min = 2, max = 2, message = "Country of origin must be an ISO 3166-1 alpha-2 code.")
            String countryOfOrigin,

            Boolean codAllowed,
            UUID sizeGuideId,
            @Valid SizeGuideOverrideDto sizeGuideOverride,
            Boolean clearDescription,
            Boolean clearHsnCode,
            Boolean clearSizeGuide,
            Boolean clearSizeGuideOverride) {}

    @Schema(description = "Detailed merchant product representation including resolved size-guide view.")
    public record ProductResponse(
            UUID id,
            String title,
            String slug,
            String description,
            ProductStatus status,
            ProductTaxClass taxClass,
            String hsnCode,
            String countryOfOrigin,
            boolean codAllowed,
            UUID sizeGuideId,
            SizeGuideOverrideDto sizeGuideOverride,
            ResolvedSizeGuideDto resolvedSizeGuide,
            Instant publishedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Summary item returned in merchant product keyset listings.")
    public record ProductSummaryResponse(
            UUID id,
            String title,
            String slug,
            ProductStatus status,
            ProductTaxClass taxClass,
            String hsnCode,
            String countryOfOrigin,
            boolean codAllowed,
            UUID sizeGuideId,
            boolean hasSizeGuideOverride,
            Instant publishedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset-paginated list of merchant products.")
    public record ProductPageResponse(List<ProductSummaryResponse> items, String nextCursor, boolean hasMore) {}
}
