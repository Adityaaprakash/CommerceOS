package com.commerceos.catalog.api.web;

import com.commerceos.catalog.application.AttributeService;
import com.commerceos.catalog.application.CatalogVariantDtos.AttributePageResponse;
import com.commerceos.catalog.application.CatalogVariantDtos.AttributeResponse;
import com.commerceos.catalog.application.CatalogVariantDtos.AttributeValueResponse;
import com.commerceos.catalog.application.CatalogVariantDtos.CreateAttributeRequest;
import com.commerceos.catalog.application.CatalogVariantDtos.CreateAttributeValueRequest;
import com.commerceos.catalog.application.CatalogVariantDtos.UpdateAttributeRequest;
import com.commerceos.catalog.application.CatalogVariantDtos.UpdateAttributeValueRequest;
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
 * Minimal tenant-scoped merchant attribute endpoints enabling generic variant axes in Phase 3B.
 */
@RestController
@RequestMapping("/api/v1/merchant/attributes")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Attributes", description = "Domain-neutral attribute and option-value management APIs")
public class MerchantAttributeController {

    private final AttributeService attributeService;

    public MerchantAttributeController(AttributeService attributeService) {
        this.attributeService = Objects.requireNonNull(attributeService, "attributeService must not be null");
    }

    @GetMapping
    @Operation(summary = "List tenant-scoped catalog attributes with keyset pagination")
    public ResponseEntity<AttributePageResponse> listAttributes(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "variantAxis", required = false) Boolean variantAxis,
            @RequestParam(value = "filterable", required = false) Boolean filterable,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        AttributePageResponse response =
                attributeService.listAttributes(actor, activeTenantId, variantAxis, filterable, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping
    @Operation(summary = "Create a generic tenant-scoped attribute definition and optional initial option values")
    public ResponseEntity<AttributeResponse> createAttribute(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateAttributeRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        AttributeResponse created = attributeService.createAttribute(actor, activeTenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/attributes/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @GetMapping("/{attributeId}")
    @Operation(summary = "Retrieve a single attribute definition with its allowed option values")
    public ResponseEntity<AttributeResponse> getAttribute(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID attributeId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        AttributeResponse response = attributeService.getAttribute(actor, activeTenantId, attributeId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PostMapping("/{attributeId}/values")
    @Operation(summary = "Add an allowed option value to an existing tenant attribute")
    public ResponseEntity<AttributeValueResponse> addAttributeValue(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID attributeId,
            @Valid @RequestBody CreateAttributeValueRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        AttributeValueResponse created =
                attributeService.addAttributeValue(actor, activeTenantId, attributeId, request);
        return ResponseEntity.created(
                        URI.create("/api/v1/merchant/attributes/" + attributeId + "/values/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @PatchMapping("/{attributeId}")
    @Operation(summary = "Update a catalog attribute label, filterable flag, or variant-axis mode (requires If-Match)")
    public ResponseEntity<AttributeResponse> updateAttribute(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID attributeId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateAttributeRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        AttributeResponse updated =
                attributeService.updateAttribute(actor, activeTenantId, attributeId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }

    @PatchMapping("/{attributeId}/values/{valueId}")
    @Operation(summary = "Update an allowed option value label or sort order (requires If-Match)")
    public ResponseEntity<AttributeValueResponse> updateAttributeValue(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID attributeId,
            @PathVariable UUID valueId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateAttributeValueRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        AttributeValueResponse updated = attributeService.updateAttributeValue(
                actor, activeTenantId, attributeId, valueId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }
}
