package com.commerceos.catalog.api.web;

import com.commerceos.catalog.application.AddonService;
import com.commerceos.catalog.application.CatalogAddonDtos.ProductAddonsResponse;
import com.commerceos.catalog.application.CatalogAddonDtos.ReplaceProductAddonsRequest;
import com.commerceos.catalog.application.CatalogCategoryDtos.ProductAttributesResponse;
import com.commerceos.catalog.application.CatalogCategoryDtos.ProductCategoriesResponse;
import com.commerceos.catalog.application.CatalogCategoryDtos.ReplaceProductAttributesRequest;
import com.commerceos.catalog.application.CatalogCategoryDtos.ReplaceProductCategoriesRequest;
import com.commerceos.catalog.application.ProductTaxonomyService;
import com.commerceos.shared.security.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant product descriptive attribute and category assignment endpoints under
 * {@code /api/v1/merchant/products/{productId}}.
 */
@RestController
@RequestMapping("/api/v1/merchant/products/{productId}")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Products", description = "Domain-neutral merchant catalog management APIs")
public class MerchantProductTaxonomyController {

    private final ProductTaxonomyService taxonomyService;
    private final AddonService addonService;

    public MerchantProductTaxonomyController(ProductTaxonomyService taxonomyService, AddonService addonService) {
        this.taxonomyService = Objects.requireNonNull(taxonomyService, "taxonomyService must not be null");
        this.addonService = Objects.requireNonNull(addonService, "addonService must not be null");
    }

    @GetMapping("/attributes")
    @Operation(summary = "List descriptive attribute values assigned to a product")
    public ResponseEntity<ProductAttributesResponse> getProductAttributes(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        ProductAttributesResponse response = taxonomyService.getProductAttributes(actor, activeTenantId, productId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.productVersion()))
                .body(response);
    }

    @PutMapping("/attributes")
    @Operation(summary = "Atomically replace descriptive attribute values on a product (requires If-Match)")
    public ResponseEntity<ProductAttributesResponse> replaceProductAttributes(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody ReplaceProductAttributesRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        ProductAttributesResponse updated =
                taxonomyService.replaceProductAttributes(actor, activeTenantId, productId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.productVersion()))
                .body(updated);
    }

    @GetMapping("/categories")
    @Operation(summary = "List categories assigned to a product")
    public ResponseEntity<ProductCategoriesResponse> getProductCategories(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        ProductCategoriesResponse response = taxonomyService.getProductCategories(actor, activeTenantId, productId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.productVersion()))
                .body(response);
    }

    @PutMapping("/categories")
    @Operation(summary = "Atomically replace categories assigned to a product (requires If-Match)")
    public ResponseEntity<ProductCategoriesResponse> replaceProductCategories(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody ReplaceProductCategoriesRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        ProductCategoriesResponse updated =
                taxonomyService.replaceProductCategories(actor, activeTenantId, productId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.productVersion()))
                .body(updated);
    }

    @GetMapping("/addons")
    @Operation(summary = "List add-ons bound to a product")
    public ResponseEntity<ProductAddonsResponse> getProductAddons(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        ProductAddonsResponse response = addonService.getProductAddons(actor, activeTenantId, productId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.productVersion()))
                .body(response);
    }

    @PutMapping("/addons")
    @Operation(summary = "Atomically replace add-ons bound to a product (requires If-Match)")
    public ResponseEntity<ProductAddonsResponse> replaceProductAddons(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody ReplaceProductAddonsRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        ProductAddonsResponse updated =
                addonService.replaceProductAddons(actor, activeTenantId, productId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.productVersion()))
                .body(updated);
    }
}
