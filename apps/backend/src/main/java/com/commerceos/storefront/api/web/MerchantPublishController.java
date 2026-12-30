package com.commerceos.storefront.api.web;

import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import com.commerceos.storefront.application.StorefrontPublishDtos.RollbackPageRequest;
import com.commerceos.storefront.application.StorefrontPublishDtos.RollbackThemeRequest;
import com.commerceos.storefront.application.StorefrontPublishDtos.StorefrontPageHistoryResponse;
import com.commerceos.storefront.application.StorefrontPublishDtos.StorefrontPublishResultResponse;
import com.commerceos.storefront.application.StorefrontPublishDtos.StorefrontThemeHistoryResponse;
import com.commerceos.storefront.application.StorefrontPublishService;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant-authenticated atomic publishing, immutable revision history, and rollback endpoints
 * for storefront themes and pages under {@code /api/v1/merchant/storefront}.
 * Requires {@code THEME_PUBLISH}; mutating publish/rollback operations also enforce fresh MFA
 * step-up and optimistic {@code If-Match} version checks.
 */
@RestController
@RequestMapping("/api/v1/merchant/storefront")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Storefront Publishing",
        description = "Atomic theme/page publishing, revision history, rollback, and fenced cache invalidation")
public class MerchantPublishController {

    private final StorefrontPublishService publishService;

    public MerchantPublishController(StorefrontPublishService publishService) {
        this.publishService = Objects.requireNonNull(publishService, "publishService must not be null");
    }

    @GetMapping("/theme/revisions")
    @Operation(summary = "List immutable theme revision history (DRAFT, PUBLISHED, ARCHIVED)")
    public ResponseEntity<StorefrontThemeHistoryResponse> listThemeRevisions(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(publishService.listThemeRevisions(actor, activeTenantId));
    }

    @PostMapping("/theme/publish")
    @Operation(summary = "Atomically publish the active DRAFT theme revision (archives previous PUBLISHED)")
    public ResponseEntity<StorefrontPublishResultResponse> publishThemeDraft(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = MerchantThemeController.parseIfMatchAllowZero(ifMatch);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(publishService.publishThemeDraft(actor, activeTenantId, expectedVersion));
    }

    @PostMapping("/theme/rollback")
    @Operation(summary = "Restore an archived theme revision as a new immutable PUBLISHED copy")
    public ResponseEntity<StorefrontPublishResultResponse> rollbackTheme(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody RollbackThemeRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = MerchantThemeController.parseIfMatchAllowZero(ifMatch);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(publishService.rollbackTheme(actor, activeTenantId, expectedVersion, request.targetThemeId()));
    }

    @GetMapping("/pages/{slug}/revisions")
    @Operation(summary = "List immutable revision history for a storefront page slug")
    public ResponseEntity<StorefrontPageHistoryResponse> listPageRevisions(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable String slug) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(publishService.listPageRevisions(actor, activeTenantId, slug));
    }

    @PostMapping("/pages/{slug}/publish")
    @Operation(summary = "Atomically publish the active DRAFT page revision for a slug")
    public ResponseEntity<StorefrontPublishResultResponse> publishPageDraft(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable String slug,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = MerchantThemeController.parseIfMatchAllowZero(ifMatch);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(publishService.publishPageDraft(actor, activeTenantId, slug, expectedVersion));
    }

    @PostMapping("/pages/{slug}/rollback")
    @Operation(summary = "Restore an archived page revision as a new immutable PUBLISHED copy")
    public ResponseEntity<StorefrontPublishResultResponse> rollbackPage(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable String slug,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody RollbackPageRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = MerchantThemeController.parseIfMatchAllowZero(ifMatch);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(publishService.rollbackPage(
                        actor, activeTenantId, slug, expectedVersion, request.targetPageId()));
    }
}
