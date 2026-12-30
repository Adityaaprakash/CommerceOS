package com.commerceos.storefront.api.web;

import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import com.commerceos.storefront.application.MerchantPageDtos.CreateDraftPageRequest;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageDetailResponse;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageListResponse;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageRevisionView;
import com.commerceos.storefront.application.MerchantPageDtos.SavePageDraftRequest;
import com.commerceos.storefront.application.MerchantPageService;
import com.commerceos.storefront.application.MerchantPageService.SavePageDraftResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant-authenticated storefront page draft and structured section authoring endpoints under
 * {@code /api/v1/merchant/storefront/pages}. Publishing and rollback are exposed via
 * {@link MerchantPublishController}.
 */
@RestController
@RequestMapping("/api/v1/merchant/storefront/pages")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Storefront Pages",
        description = "Tenant-scoped storefront page drafts, SEO metadata, and validated structured sections")
public class MerchantPageController {

    private final MerchantPageService pageService;

    public MerchantPageController(MerchantPageService pageService) {
        this.pageService = Objects.requireNonNull(pageService, "pageService must not be null");
    }

    @GetMapping
    @Operation(summary = "List storefront pages combining immutable published snapshots with active private drafts")
    public ResponseEntity<MerchantPageListResponse> listPages(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(pageService.listPages(actor, activeTenantId));
    }

    @GetMapping("/{slug}")
    @Operation(summary = "Read published snapshot and active private draft details for a storefront page slug")
    public ResponseEntity<MerchantPageDetailResponse> getPage(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable String slug) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantPageDetailResponse detail = pageService.getPage(actor, activeTenantId, slug);
        long etagVersion = detail.draft() == null ? 0L : detail.draft().version();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(etagVersion))
                .body(detail);
    }

    @PostMapping
    @Operation(summary = "Create a new private DRAFT storefront page with a non-reserved unique slug")
    public ResponseEntity<MerchantPageRevisionView> createDraftPage(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateDraftPageRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantPageRevisionView created = pageService.createDraftPage(actor, activeTenantId, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @PutMapping("/{slug}/draft")
    @Operation(summary = "Create (If-Match: \"0\") or update a private DRAFT revision for an existing page slug")
    public ResponseEntity<MerchantPageRevisionView> savePageDraft(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable String slug,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody SavePageDraftRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = MerchantThemeController.parseIfMatchAllowZero(ifMatch);
        SavePageDraftResult result = pageService.savePageDraft(actor, activeTenantId, slug, expectedVersion, request);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(result.revision().version()))
                .body(result.revision());
    }
}
