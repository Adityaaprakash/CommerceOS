package com.commerceos.catalog.api.web;

import com.commerceos.catalog.application.CatalogCollectionDtos.CollectionPageResponse;
import com.commerceos.catalog.application.CatalogCollectionDtos.CollectionResponse;
import com.commerceos.catalog.application.CatalogCollectionDtos.CreateCollectionRequest;
import com.commerceos.catalog.application.CatalogCollectionDtos.ReplaceCollectionProductsRequest;
import com.commerceos.catalog.application.CatalogCollectionDtos.UpdateCollectionRequest;
import com.commerceos.catalog.application.CollectionService;
import com.commerceos.catalog.domain.CollectionStatus;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-scoped merchant collection lifecycle and manual product-ordering endpoints.
 */
@RestController
@RequestMapping("/api/v1/merchant/collections")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Collections", description = "Manually curated ordered collection lifecycle APIs")
public class MerchantCollectionController {

    private final CollectionService collectionService;

    public MerchantCollectionController(CollectionService collectionService) {
        this.collectionService = Objects.requireNonNull(collectionService, "collectionService must not be null");
    }

    @GetMapping
    @Operation(summary = "List tenant-scoped collections with keyset pagination")
    public ResponseEntity<CollectionPageResponse> listCollections(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "status", required = false) CollectionStatus status,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        CollectionPageResponse page = collectionService.listCollections(actor, activeTenantId, status, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    @PostMapping
    @Operation(summary = "Create a manually curated collection in DRAFT status")
    public ResponseEntity<CollectionResponse> createCollection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateCollectionRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        CollectionResponse created = collectionService.createCollection(actor, activeTenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/collections/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @GetMapping("/{collectionId}")
    @Operation(summary = "Retrieve a single collection and its manually ordered products")
    public ResponseEntity<CollectionResponse> getCollection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID collectionId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        CollectionResponse response = collectionService.getCollection(actor, activeTenantId, collectionId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PatchMapping("/{collectionId}")
    @Operation(summary = "Update collection metadata (requires If-Match; slug immutable once PUBLISHED)")
    public ResponseEntity<CollectionResponse> updateCollection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID collectionId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateCollectionRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        CollectionResponse updated =
                collectionService.updateCollection(actor, activeTenantId, collectionId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }

    @PutMapping("/{collectionId}/products")
    @Operation(summary = "Atomically replace and reorder products belonging to a collection (requires If-Match)")
    public ResponseEntity<CollectionResponse> replaceCollectionProducts(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID collectionId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody ReplaceCollectionProductsRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        CollectionResponse updated = collectionService.replaceCollectionProducts(
                actor, activeTenantId, collectionId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }

    @PostMapping("/{collectionId}/publish")
    @Operation(summary = "Validate and publish a DRAFT collection (requires ACTIVE tenant & If-Match)")
    public ResponseEntity<CollectionResponse> publishCollection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID collectionId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        CollectionResponse published =
                collectionService.publishCollection(actor, activeTenantId, collectionId, expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(published.version()))
                .body(published);
    }

    @PostMapping("/{collectionId}/archive")
    @Operation(summary = "Archive a collection without deleting assigned products (requires If-Match)")
    public ResponseEntity<CollectionResponse> archiveCollection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID collectionId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        CollectionResponse archived =
                collectionService.archiveCollection(actor, activeTenantId, collectionId, expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(archived.version()))
                .body(archived);
    }
}
