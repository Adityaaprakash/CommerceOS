package com.commerceos.catalog.api.web;

import com.commerceos.catalog.application.MediaDtos.InitiateMediaUploadRequest;
import com.commerceos.catalog.application.MediaDtos.InitiateMediaUploadResponse;
import com.commerceos.catalog.application.MediaDtos.ProductImageListResponse;
import com.commerceos.catalog.application.MediaDtos.ProductImageResponse;
import com.commerceos.catalog.application.MediaDtos.UpdateProductImageRequest;
import com.commerceos.catalog.application.MediaService;
import com.commerceos.shared.security.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-scoped merchant endpoints for server-authorized quarantine media uploads,
 * completion signaling, scan status inspection, and product gallery metadata updates.
 */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Media", description = "Secure quarantine upload and sanitized product image APIs")
public class MerchantMediaController {

    private final MediaService mediaService;

    public MerchantMediaController(MediaService mediaService) {
        this.mediaService = Objects.requireNonNull(mediaService, "mediaService must not be null");
    }

    @PostMapping("/api/v1/merchant/media/uploads")
    @Operation(summary = "Initiate a private quarantine media upload and obtain presigned POST authorization")
    public ResponseEntity<InitiateMediaUploadResponse> initiateUpload(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody InitiateMediaUploadRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        InitiateMediaUploadResponse created = mediaService.initiateUpload(actor, activeTenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/media/uploads/" + created.mediaId()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @PostMapping("/api/v1/merchant/media/uploads/{mediaId}/complete")
    @Operation(
            summary =
                    "Signal upload completion and queue asynchronous ClamAV scan and sanitization (requires If-Match)")
    public ResponseEntity<ProductImageResponse> completeUpload(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID mediaId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        ProductImageResponse updated = mediaService.completeUpload(actor, activeTenantId, mediaId, expectedVersion);
        return ResponseEntity.accepted()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }

    @GetMapping("/api/v1/merchant/media/uploads/{mediaId}")
    @Operation(summary = "Retrieve upload processing status and verified safe derivative metadata")
    public ResponseEntity<ProductImageResponse> getMediaUploadStatus(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID mediaId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        ProductImageResponse image = mediaService.getMediaUploadStatus(actor, activeTenantId, mediaId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(image.version()))
                .body(image);
    }

    @GetMapping("/api/v1/merchant/products/{productId}/images")
    @Operation(summary = "List product images and media processing states for a product")
    public ResponseEntity<ProductImageListResponse> listProductImages(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        ProductImageListResponse response = mediaService.listProductImages(actor, activeTenantId, productId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PatchMapping("/api/v1/merchant/products/{productId}/images/{mediaId}")
    @Operation(
            summary = "Update product image alt text, sort order, variant binding, or active flag (requires If-Match)")
    public ResponseEntity<ProductImageResponse> updateProductImage(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @PathVariable UUID mediaId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateProductImageRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        ProductImageResponse updated =
                mediaService.updateProductImage(actor, activeTenantId, productId, mediaId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }
}
