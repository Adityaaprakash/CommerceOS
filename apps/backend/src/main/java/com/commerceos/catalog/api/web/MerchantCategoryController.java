package com.commerceos.catalog.api.web;

import com.commerceos.catalog.application.CatalogCategoryDtos.CategoryPageResponse;
import com.commerceos.catalog.application.CatalogCategoryDtos.CategoryResponse;
import com.commerceos.catalog.application.CatalogCategoryDtos.CreateCategoryRequest;
import com.commerceos.catalog.application.CatalogCategoryDtos.UpdateCategoryRequest;
import com.commerceos.catalog.application.CategoryService;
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
 * Tenant-scoped merchant category tree management endpoints.
 */
@RestController
@RequestMapping("/api/v1/merchant/categories")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Categories", description = "Acyclic tenant-scoped category tree management APIs")
public class MerchantCategoryController {

    private final CategoryService categoryService;

    public MerchantCategoryController(CategoryService categoryService) {
        this.categoryService = Objects.requireNonNull(categoryService, "categoryService must not be null");
    }

    @GetMapping
    @Operation(summary = "List tenant-scoped catalog categories with keyset pagination")
    public ResponseEntity<CategoryPageResponse> listCategories(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "parentId", required = false) UUID parentId,
            @RequestParam(value = "rootOnly", required = false) Boolean rootOnly,
            @RequestParam(value = "active", required = false) Boolean active,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        CategoryPageResponse page =
                categoryService.listCategories(actor, activeTenantId, parentId, rootOnly, active, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    @PostMapping
    @Operation(summary = "Create a tenant-scoped catalog category")
    public ResponseEntity<CategoryResponse> createCategory(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateCategoryRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        CategoryResponse created = categoryService.createCategory(actor, activeTenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/categories/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @GetMapping("/{categoryId}")
    @Operation(summary = "Retrieve a single tenant-scoped category")
    public ResponseEntity<CategoryResponse> getCategory(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID categoryId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        CategoryResponse response = categoryService.getCategory(actor, activeTenantId, categoryId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PatchMapping("/{categoryId}")
    @Operation(summary = "Update, move, or toggle activation of a category (requires If-Match)")
    public ResponseEntity<CategoryResponse> updateCategory(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID categoryId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateCategoryRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        CategoryResponse updated =
                categoryService.updateCategory(actor, activeTenantId, categoryId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }
}
