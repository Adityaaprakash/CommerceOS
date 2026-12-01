package com.commerceos.catalog.application;

import com.commerceos.catalog.domain.CollectionStatus;
import com.commerceos.catalog.domain.ProductStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 DTOs for tenant-scoped manually ordered collections and collection lifecycle actions.
 */
public final class CatalogCollectionDtos {

    private CatalogCollectionDtos() {}

    @Schema(description = "Request to create a tenant-scoped curated collection in DRAFT status.")
    public record CreateCollectionRequest(
            @NotBlank(message = "Collection slug is required.")
            @Size(min = 2, max = 160, message = "Collection slug must be between 2 and 160 characters.")
            String slug,

            @NotBlank(message = "Collection title is required.")
            @Size(max = 200, message = "Collection title must not exceed 200 characters.")
            String title,

            @Size(max = 2000, message = "Collection description must not exceed 2000 characters.")
            String description) {}

    @Schema(description = "Partial update request for a collection (requires If-Match).")
    public record UpdateCollectionRequest(
            @Size(min = 2, max = 160, message = "Collection slug must be between 2 and 160 characters.")
            String slug,

            @Size(max = 200, message = "Collection title must not exceed 200 characters.")
            String title,

            @Size(max = 2000, message = "Collection description must not exceed 2000 characters.")
            String description,

            Boolean clearDescription) {}

    @Schema(description = "Ordered product membership replacement command for a manual collection.")
    public record ReplaceCollectionProductsRequest(
            @NotNull(message = "productIds list is required.")
            @Size(max = 200, message = "A manual collection supports at most 200 products.")
            List<UUID> productIds) {}

    @Schema(description = "Ordered product entry inside a merchant collection response.")
    public record CollectionProductItemDto(
            UUID productId, String slug, String title, ProductStatus status, int position) {}

    @Schema(description = "Detailed merchant collection representation including manually ordered products.")
    public record CollectionResponse(
            UUID id,
            String slug,
            String title,
            String description,
            CollectionStatus status,
            long revision,
            Instant publishedAt,
            List<CollectionProductItemDto> products,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Summary item for keyset-paginated merchant collection listings.")
    public record CollectionSummaryResponse(
            UUID id,
            String slug,
            String title,
            CollectionStatus status,
            long revision,
            Instant publishedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset-paginated merchant collections response.")
    public record CollectionPageResponse(List<CollectionSummaryResponse> items, String nextCursor, boolean hasMore) {}
}
