package com.commerceos.catalog.application;

import com.commerceos.catalog.domain.ProductImageStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * OpenAPI 3.1 DTOs for secure merchant media upload initiation, completion, and product image management.
 */
public final class MediaDtos {

    private MediaDtos() {}

    @Schema(description = "Request to initiate a server-authorized quarantine upload for a product image.")
    public record InitiateMediaUploadRequest(
            @NotNull(message = "Product identifier is required.")
            UUID productId,

            UUID variantId,

            @NotBlank(message = "Content type is required.")
            @Size(max = 64, message = "Content type must not exceed 64 characters.")
            String contentType,

            @NotNull(message = "Expected file size in bytes is required.")
            Long sizeBytes,

            @NotBlank(message = "Descriptive alt text is required.")
            @Size(max = 300, message = "Alt text must not exceed 300 characters.")
            String altText,

            Integer sortOrder) {}

    @Schema(
            description =
                    "Short-lived presigned upload authorization scoped strictly to the server-generated quarantine key.")
    public record UploadAuthorizationDto(
            String method,
            String url,
            Map<String, String> formFields,
            Map<String, String> requiredHeaders,
            long maxBytes,
            Instant expiresAt) {}

    @Schema(description = "Response returned after initiating an upload in UPLOADING status.")
    public record InitiateMediaUploadResponse(
            UUID mediaId,
            UUID productId,
            UUID variantId,
            ProductImageStatus status,
            String expectedContentType,
            long expectedSizeBytes,
            String altText,
            int sortOrder,
            UploadAuthorizationDto uploadAuthorization,
            long version,
            Instant createdAt) {}

    @Schema(
            description =
                    "Merchant-safe product image and media processing status representation (never exposes quarantine locations or originals).")
    public record ProductImageResponse(
            UUID id,
            UUID productId,
            UUID variantId,
            ProductImageStatus status,
            boolean active,
            String altText,
            int sortOrder,
            String expectedContentType,
            long expectedSizeBytes,
            String verifiedContentType,
            Long verifiedSizeBytes,
            String checksum,
            Integer derivativeWidth,
            Integer derivativeHeight,
            String objectKey,
            String rejectionReason,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Active non-rejected gallery images attached to a product.")
    public record ProductImageListResponse(List<ProductImageResponse> items) {}

    @Schema(
            description =
                    "Partial update request for product image metadata (requires If-Match; processing states are server-owned).")
    public record UpdateProductImageRequest(
            @Size(max = 300, message = "Alt text must not exceed 300 characters.")
            String altText,

            Integer sortOrder,
            UUID variantId,
            Boolean clearVariant,
            Boolean active) {}
}
