package com.commerceos.catalog.api.web;

import com.commerceos.catalog.application.AddonService;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonDefinitionResponse;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonPageResponse;
import com.commerceos.catalog.application.CatalogAddonDtos.CreateAddonRequest;
import com.commerceos.catalog.application.CatalogAddonDtos.UpdateAddonRequest;
import com.commerceos.catalog.domain.AddonType;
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
 * Merchant REST APIs for domain-neutral generic add-on definitions under {@code /api/v1/merchant/addons}.
 */
@RestController
@RequestMapping("/api/v1/merchant/addons")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Add-Ons", description = "Domain-neutral generic catalog add-on definitions")
public class MerchantAddonController {

    private final AddonService addonService;

    public MerchantAddonController(AddonService addonService) {
        this.addonService = Objects.requireNonNull(addonService, "addonService must not be null");
    }

    @GetMapping
    @Operation(summary = "List tenant-scoped add-on definitions with keyset pagination")
    public ResponseEntity<AddonPageResponse> listAddons(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "type", required = false) AddonType type,
            @RequestParam(value = "active", required = false) Boolean active,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        AddonPageResponse response = addonService.listAddons(actor, activeTenantId, type, active, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping
    @Operation(summary = "Create a tenant-scoped generic add-on definition (TEXT, NUMBER, or OPTION_COMPONENT)")
    public ResponseEntity<AddonDefinitionResponse> createAddon(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateAddonRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        AddonDefinitionResponse created = addonService.createAddon(actor, activeTenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/addons/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @GetMapping("/{addonId}")
    @Operation(summary = "Get a single add-on definition with current ETag version")
    public ResponseEntity<AddonDefinitionResponse> getAddon(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID addonId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        AddonDefinitionResponse response = addonService.getAddon(actor, activeTenantId, addonId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PatchMapping("/{addonId}")
    @Operation(
            summary = "Update add-on label, price, validation schema, component variant, or active status (If-Match)")
    public ResponseEntity<AddonDefinitionResponse> updateAddon(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID addonId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateAddonRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        AddonDefinitionResponse updated =
                addonService.updateAddon(actor, activeTenantId, addonId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }
}
