package com.commerceos.catalog.api.web;

import com.commerceos.catalog.application.CatalogDtos.CreateSizeGuideRequest;
import com.commerceos.catalog.application.CatalogDtos.SizeGuidePageResponse;
import com.commerceos.catalog.application.CatalogDtos.SizeGuideResponse;
import com.commerceos.catalog.application.CatalogDtos.UpdateSizeGuideRequest;
import com.commerceos.catalog.application.SizeGuideService;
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
 * Tenant-scoped reusable size-guide template endpoints under {@code /api/v1/merchant/size-guides}.
 */
@RestController
@RequestMapping("/api/v1/merchant/size-guides")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Size Guides", description = "Domain-neutral reusable size-guide template APIs")
public class MerchantSizeGuideController {

    private final SizeGuideService sizeGuideService;

    public MerchantSizeGuideController(SizeGuideService sizeGuideService) {
        this.sizeGuideService = Objects.requireNonNull(sizeGuideService, "sizeGuideService must not be null");
    }

    @GetMapping
    @Operation(summary = "List reusable size-guide templates in the selected merchant workspace")
    public ResponseEntity<SizeGuidePageResponse> listSizeGuides(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "active", required = false) Boolean active,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        SizeGuidePageResponse response = sizeGuideService.listSizeGuides(actor, activeTenantId, active, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping
    @Operation(summary = "Create a reusable tenant-scoped size-guide template")
    public ResponseEntity<SizeGuideResponse> createSizeGuide(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateSizeGuideRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        SizeGuideResponse created = sizeGuideService.createSizeGuide(actor, activeTenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/size-guides/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @GetMapping("/{sizeGuideId}")
    @Operation(summary = "Retrieve a single reusable size-guide template")
    public ResponseEntity<SizeGuideResponse> getSizeGuide(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID sizeGuideId) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        SizeGuideResponse guide = sizeGuideService.getSizeGuide(actor, activeTenantId, sizeGuideId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(guide.version()))
                .body(guide);
    }

    @PatchMapping("/{sizeGuideId}")
    @Operation(summary = "Update a reusable size-guide template (requires If-Match)")
    public ResponseEntity<SizeGuideResponse> updateSizeGuide(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID sizeGuideId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateSizeGuideRequest request) {
        UUID activeTenantId = PreconditionHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = PreconditionHeaders.parseRequiredVersion(ifMatch);
        SizeGuideResponse updated =
                sizeGuideService.updateSizeGuide(actor, activeTenantId, sizeGuideId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }
}
