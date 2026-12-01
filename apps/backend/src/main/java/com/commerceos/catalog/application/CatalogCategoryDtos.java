package com.commerceos.catalog.application;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 DTOs for tenant-scoped hierarchical categories and product taxonomy assignments.
 */
public final class CatalogCategoryDtos {

    private CatalogCategoryDtos() {}

    @Schema(description = "Request to create a tenant-scoped catalog category node.")
    public record CreateCategoryRequest(
            UUID parentId,

            @NotBlank(message = "Category slug is required.")
            @Size(min = 2, max = 160, message = "Category slug must be between 2 and 160 characters.")
            String slug,

            @NotBlank(message = "Category title is required.")
            @Size(max = 160, message = "Category title must not exceed 160 characters.")
            String title,

            Integer sortOrder,
            Boolean active) {}

    @Schema(description = "Partial update request for a catalog category node (requires If-Match).")
    public record UpdateCategoryRequest(
            UUID parentId,
            Boolean clearParent,

            @Size(min = 2, max = 160, message = "Category slug must be between 2 and 160 characters.")
            String slug,

            @Size(max = 160, message = "Category title must not exceed 160 characters.")
            String title,

            Integer sortOrder,
            Boolean active) {}

    @Schema(description = "Merchant category representation including ancestor-derived effective visibility.")
    public record CategoryResponse(
            UUID id,
            UUID parentId,
            String slug,
            String title,
            int sortOrder,
            boolean active,
            boolean effectiveActive,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset-paginated list of merchant categories.")
    public record CategoryPageResponse(List<CategoryResponse> items, String nextCursor, boolean hasMore) {}

    @Schema(description = "Atomic full-set replacement of descriptive attribute value IDs on a product.")
    public record ReplaceProductAttributesRequest(
            @Size(max = 50, message = "At most 50 descriptive attribute values are permitted per product.")
            List<UUID> attributeValueIds) {}

    @Schema(description = "Assigned descriptive attribute value summary on a product.")
    public record ProductAttributeAssignmentDto(
            UUID attributeId,
            String attributeCode,
            String attributeLabel,
            String attributeType,
            boolean filterable,
            UUID attributeValueId,
            String valueCode,
            String valueLabel) {}

    @Schema(description = "Product descriptive attribute assignments response with current product version.")
    public record ProductAttributesResponse(
            UUID productId, List<ProductAttributeAssignmentDto> items, long productVersion) {}

    @Schema(description = "Atomic full-set replacement of category IDs assigned to a product.")
    public record ReplaceProductCategoriesRequest(
            @Size(max = 20, message = "At most 20 categories are permitted per product.")
            List<UUID> categoryIds) {}

    @Schema(description = "Product category assignments response with current product version.")
    public record ProductCategoriesResponse(UUID productId, List<CategoryResponse> items, long productVersion) {}
}
