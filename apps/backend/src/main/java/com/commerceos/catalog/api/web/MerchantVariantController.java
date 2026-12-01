package com.commerceos.catalog.api.web;

import com.commerceos.catalog.application.CatalogVariantDtos.CreateVariantRequest;
import com.commerceos.catalog.application.CatalogVariantDtos.UpdateVariantRequest;
import com.commerceos.catalog.application.CatalogVariantDtos.VariantListResponse;
import com.commerceos.catalog.application.CatalogVariantDtos.VariantResponse;
import com.commerceos.catalog.application.VariantService;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-scoped merchant endpoints managing SKU variants under {@code /api/v1/merchant/products/{productId}/variants}.
 */
@RestController
@RequestMapping("/api/v1/merchant/products/{productId}/variants")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Variants", description = "Domain-neutral SKU variant, option combination, and pricing APIs")
public class MerchantVariantController {

    private final VariantService variantService;

    public MerchantVariantController(VariantService variantService) {
        this.variantService = Objects.requireNonNull(variantService, "variantService must not be null");
    }

    @GetMapping
    @Operation(summary = "List SKU variants belonging to a product in the selected merchant workspace")
    public ResponseEntity<VariantListResponse> listVariants(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        VariantListResponse response = variantService.listVariants(actor, activeTenantId, productId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping
    @Operation(summary = "Create a SKU variant under an existing product")
    public ResponseEntity<VariantResponse> createVariant(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @Valid @RequestBody CreateVariantRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        VariantResponse created = variantService.createVariant(actor, activeTenantId, productId, request);
        return ResponseEntity.created(
                        URI.create("/api/v1/merchant/products/" + productId + "/variants/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @GetMapping("/{variantId}")
    @Operation(summary = "Retrieve a single product variant bound to the product and workspace")
    public ResponseEntity<VariantResponse> getVariant(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @PathVariable UUID variantId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        VariantResponse variant = variantService.getVariant(actor, activeTenantId, productId, variantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(variant.version()))
                .body(variant);
    }

    @PatchMapping("/{variantId}")
    @Operation(summary = "Update a SKU variant (requires If-Match)")
    public ResponseEntity<VariantResponse> updateVariant(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID productId,
            @PathVariable UUID variantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateVariantRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        VariantResponse updated =
                variantService.updateVariant(actor, activeTenantId, productId, variantId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }
}
