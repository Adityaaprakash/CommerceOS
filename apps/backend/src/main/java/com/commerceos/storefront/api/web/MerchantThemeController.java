package com.commerceos.storefront.api.web;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import com.commerceos.storefront.application.MerchantThemeDtos.MerchantThemeMediaListResponse;
import com.commerceos.storefront.application.MerchantThemeDtos.MerchantThemeRevisionView;
import com.commerceos.storefront.application.MerchantThemeDtos.MerchantThemeStateResponse;
import com.commerceos.storefront.application.MerchantThemeDtos.SaveThemeDraftRequest;
import com.commerceos.storefront.application.MerchantThemeDtos.ThemeDraftValidationResponse;
import com.commerceos.storefront.application.MerchantThemeService;
import com.commerceos.storefront.application.MerchantThemeService.SaveDraftResult;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant-authenticated storefront theme draft and validation endpoints under
 * {@code /api/v1/merchant/storefront/theme}. Publishing and rollback are exposed via
 * {@link MerchantPublishController}.
 */
@RestController
@RequestMapping("/api/v1/merchant/storefront/theme")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Storefront Theme",
        description = "Tenant-scoped constrained theme draft editing and WCAG 2.2 AA contrast validation")
public class MerchantThemeController {

    private final MerchantThemeService themeService;

    public MerchantThemeController(MerchantThemeService themeService) {
        this.themeService = Objects.requireNonNull(themeService, "themeService must not be null");
    }

    @GetMapping
    @Operation(summary = "Read authoritative published theme snapshot, active draft, and contrast checks")
    public ResponseEntity<MerchantThemeStateResponse> getThemeState(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantThemeStateResponse state = themeService.getThemeState(actor, activeTenantId);
        long etagVersion = state.draft() == null ? 0L : state.draft().version();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(etagVersion))
                .body(state);
    }

    @GetMapping("/draft")
    @Operation(summary = "Read the active editable DRAFT theme revision")
    public ResponseEntity<MerchantThemeRevisionView> getThemeDraft(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantThemeRevisionView draft = themeService.getThemeDraft(actor, activeTenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(draft.version()))
                .body(draft);
    }

    @PutMapping("/draft")
    @Operation(summary = "Create (If-Match: \"0\") or update the active DRAFT theme revision")
    public ResponseEntity<MerchantThemeRevisionView> saveThemeDraft(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody SaveThemeDraftRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = parseIfMatchAllowZero(ifMatch);
        SaveDraftResult result = themeService.saveDraft(actor, activeTenantId, expectedVersion, request);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(result.revision().version()))
                .body(result.revision());
    }

    @PostMapping("/draft/validate")
    @Operation(summary = "Validate a candidate theme configuration and WCAG 2.2 AA contrast without persisting")
    public ResponseEntity<ThemeDraftValidationResponse> validateDraft(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody SaveThemeDraftRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(themeService.validateDraft(actor, activeTenantId, request));
    }

    @GetMapping("/media")
    @Operation(summary = "List tenant-owned published media derivatives eligible for storefront theme branding")
    public ResponseEntity<MerchantThemeMediaListResponse> listPublishedMedia(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new MerchantThemeMediaListResponse(themeService.listPublishedMedia(actor, activeTenantId)));
    }

    static long parseIfMatchAllowZero(String rawHeader) {
        if (rawHeader == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "If-Match header is required (\"0\" to create first draft, or current ETag version to update).");
        }
        String trimmed = rawHeader.trim();
        if (trimmed.isEmpty() || "*".equals(trimmed) || trimmed.contains(",")) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "If-Match header must specify a single numeric ETag version.");
        }
        if (trimmed.startsWith("W/") || trimmed.startsWith("w/")) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Weak ETags are not permitted for mutation If-Match preconditions.");
        }
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        try {
            long version = Long.parseLong(trimmed);
            if (version < 0L) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "If-Match version must be 0 or a positive integer.");
            }
            return version;
        } catch (NumberFormatException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "If-Match header is not a valid numeric ETag version.");
        }
    }
}
