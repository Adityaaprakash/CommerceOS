package com.commerceos.catalog.application;

import com.commerceos.catalog.domain.AttributeType;
import com.commerceos.catalog.domain.DimensionUnit;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 DTOs for domain-neutral attribute definitions and product SKU variants.
 */
public final class CatalogVariantDtos {

    private CatalogVariantDtos() {}

    @Schema(description = "Initial or appended option value definition for a tenant-scoped attribute.")
    public record CreateAttributeValueRequest(
            @NotBlank(message = "Option value code is required.")
            @Size(max = 64, message = "Option value code must not exceed 64 characters.")
            String code,

            @NotBlank(message = "Option value label is required.")
            @Size(max = 120, message = "Option value label must not exceed 120 characters.")
            String label,

            Integer sortOrder) {}

    @Schema(description = "Request to create a generic tenant-scoped catalog attribute.")
    public record CreateAttributeRequest(
            @NotBlank(message = "Attribute code is required.")
            @Size(max = 64, message = "Attribute code must not exceed 64 characters.")
            String code,

            @NotBlank(message = "Attribute label is required.")
            @Size(max = 120, message = "Attribute label must not exceed 120 characters.")
            String label,

            @NotNull(message = "Attribute type is required.")
            AttributeType type,

            Boolean filterable,
            Boolean variantAxis,
            @Size(max = 100) List<@Valid CreateAttributeValueRequest> values) {}

    @Schema(description = "Allowed option value representation.")
    public record AttributeValueResponse(UUID id, String code, String label, int sortOrder, long version) {}

    @Schema(description = "Tenant-scoped generic attribute with its allowed values.")
    public record AttributeResponse(
            UUID id,
            String code,
            String label,
            AttributeType type,
            boolean filterable,
            boolean variantAxis,
            List<AttributeValueResponse> values,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset-paginated list of tenant attributes.")
    public record AttributePageResponse(List<AttributeResponse> items, String nextCursor, boolean hasMore) {}

    @Schema(description = "Partial update request for an existing attribute definition (requires If-Match).")
    public record UpdateAttributeRequest(
            @Size(max = 120, message = "Attribute label must not exceed 120 characters.")
            String label,

            Boolean filterable,
            Boolean variantAxis) {}

    @Schema(description = "Partial update request for an existing attribute value (requires If-Match).")
    public record UpdateAttributeValueRequest(
            @Size(max = 120, message = "Option value label must not exceed 120 characters.")
            String label,

            Integer sortOrder) {}

    @Schema(description = "Physical parcel dimensions in explicit engineering units.")
    public record PackageDimensionsDto(
            @NotNull(message = "Dimension unit is required.")
            DimensionUnit unit,

            @NotNull(message = "Length is required.") BigDecimal length,
            @NotNull(message = "Width is required.") BigDecimal width,
            @NotNull(message = "Height is required.") BigDecimal height) {}

    @Schema(description = "Validated option axis and value selection for a product variant.")
    public record VariantOptionSelectionRequest(
            @NotNull(message = "Attribute identifier is required.")
            UUID attributeId,

            @NotNull(message = "Attribute value identifier is required.")
            UUID attributeValueId) {}

    @Schema(description = "Resolved option axis and value returned for a variant.")
    public record VariantOptionResponse(
            UUID attributeId,
            String attributeCode,
            String attributeLabel,
            UUID attributeValueId,
            String valueCode,
            String valueLabel) {}

    @Schema(description = "Request to create a SKU variant under an existing product.")
    public record CreateVariantRequest(
            @NotBlank(message = "SKU is required.")
            @Size(min = 2, max = 64, message = "SKU must be between 2 and 64 characters.")
            String sku,

            @NotNull(message = "Price in integer paise is required.")
            Long pricePaise,

            Long compareAtPaise,

            @Size(min = 3, max = 3, message = "Currency must be a 3-letter ISO-4217 code.")
            String currency,

            @NotNull(message = "Weight in grams is required.")
            Integer weightG,

            @Valid PackageDimensionsDto dimensions,
            @Size(max = 8) List<@Valid VariantOptionSelectionRequest> options,
            Boolean active) {}

    @Schema(description = "Partial update request for a product variant (requires If-Match).")
    public record UpdateVariantRequest(
            @Size(min = 2, max = 64, message = "SKU must be between 2 and 64 characters.")
            String sku,

            Long pricePaise,
            Long compareAtPaise,
            Boolean clearCompareAtPrice,

            @Size(min = 3, max = 3, message = "Currency must be a 3-letter ISO-4217 code.")
            String currency,

            Integer weightG,
            @Valid PackageDimensionsDto dimensions,
            Boolean clearDimensions,
            @Size(max = 8) List<@Valid VariantOptionSelectionRequest> options,
            Boolean active) {}

    @Schema(description = "Merchant variant representation.")
    public record VariantResponse(
            UUID id,
            UUID productId,
            String sku,
            String optionSignature,
            long pricePaise,
            Long compareAtPaise,
            String currency,
            boolean active,
            int weightG,
            PackageDimensionsDto dimensions,
            List<VariantOptionResponse> options,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "List of variants belonging to a product.")
    public record VariantListResponse(List<VariantResponse> items) {}
}
