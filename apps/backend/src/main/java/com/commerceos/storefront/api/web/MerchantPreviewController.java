package com.commerceos.storefront.api.web;

import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import com.commerceos.storefront.application.StorefrontPreviewDtos.IssuePreviewTokenRequest;
import com.commerceos.storefront.application.StorefrontPreviewDtos.IssuedPreviewTokenResponse;
import com.commerceos.storefront.application.StorefrontPreviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant-authenticated issuance of short-lived signed draft preview tokens.
 */
@RestController
@RequestMapping("/api/v1/merchant/storefront/preview-tokens")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Storefront Preview",
        description = "Issue short-lived read-only signed preview tokens for saved theme/page drafts")
public class MerchantPreviewController {

    private final StorefrontPreviewService previewService;

    public MerchantPreviewController(StorefrontPreviewService previewService) {
        this.previewService = Objects.requireNonNull(previewService, "previewService must not be null");
    }

    @PostMapping
    @Operation(summary = "Issue a tenant-bound, revision-bound signed preview link for the saved draft")
    public ResponseEntity<IssuedPreviewTokenResponse> issuePreviewToken(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestBody(required = false) IssuePreviewTokenRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        IssuedPreviewTokenResponse issued = previewService.issuePreviewToken(actor, activeTenantId, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("Referrer-Policy", "no-referrer")
                .body(issued);
    }
}
