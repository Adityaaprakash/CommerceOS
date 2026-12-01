package com.commerceos.catalog.api.web;

import com.commerceos.catalog.application.CatalogDtos.CreateProductRequest;
import com.commerceos.catalog.application.CatalogDtos.ProductPageResponse;
import com.commerceos.catalog.application.CatalogDtos.ProductResponse;
import com.commerceos.catalog.application.CatalogDtos.UpdateProductRequest;
import com.commerceos.catalog.application.ProductService;
import com.commerceos.catalog.domain.ProductStatus;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-scoped merchant product catalog management endpoints under {@code /api/v1/merchant/products}.
 */
@RestController
@RequestMapping("/api/v1/merchant/products")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Products", description = "Domain-neutral product catalog, metadata, and lifecycle APIs")
public class MerchantProductController {

    private final ProductService productService;

    public MerchantProductController(ProductService productService) {
        this.productService = Objects.requireNonNull(productService, "productService must not be null");
    }

    @GetMapping
    @Operation(summary = "List products in the selected merchant workspace with keyset pagination")
    public ResponseEntity<ProductPageResponse> listProducts(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "status", required = false) ProductStatus status,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        ProductPageResponse response = productService.listProducts(actor, activeTenantId, status, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping
    @Operation(summary = "Create a new product in DRAFT status")
    public ResponseEntity<ProductResponse> createProduct(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateProductRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        ProductResponse created = productService.createProduct(actor, activeTenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/products/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @GetMapping("/{productId}")
    @Operation(summary = "Retrieve a single product with resolved size-guide view")
    public ResponseEntity<ProductResponse> getProduct(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        ProductResponse product = productService.getProduct(actor, activeTenantId, productId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(product.version()))
                .body(product);
    }

    @PatchMapping("/{productId}")
    @Operation(summary = "Update product metadata and size-guide configuration (requires If-Match)")
    public ResponseEntity<ProductResponse> updateProduct(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateProductRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        ProductResponse updated =
                productService.updateProduct(actor, activeTenantId, productId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }

    @PostMapping("/{productId}/publish")
    @Operation(summary = "Publish a DRAFT product after centralized publication validation (requires If-Match)")
    public ResponseEntity<ProductResponse> publishProduct(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        ProductResponse published = productService.publishProduct(actor, activeTenantId, productId, expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(published.version()))
                .body(published);
    }

    @PostMapping("/{productId}/archive")
    @Operation(summary = "Archive a product while preserving historical metadata (requires If-Match)")
    public ResponseEntity<ProductResponse> archiveProduct(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        ProductResponse archived = productService.archiveProduct(actor, activeTenantId, productId, expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(archived.version()))
                .body(archived);
    }
}
