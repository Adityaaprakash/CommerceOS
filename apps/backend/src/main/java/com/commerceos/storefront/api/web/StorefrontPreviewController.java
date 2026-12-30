package com.commerceos.storefront.api.web;

import com.commerceos.storefront.application.StorefrontPreviewDtos.StorefrontPreviewSnapshotResponse;
import com.commerceos.storefront.application.StorefrontPreviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dedicated signed-preview resolution endpoint isolated from anonymous {@code /api/v1/storefront/**}.
 * Accepts the preview token strictly via {@code X-Preview-Token} header so tokens never appear in
 * backend URL access logs.
 */
@RestController
@RequestMapping("/api/v1/storefront-preview")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Storefront Draft Preview",
        description = "Read-only signed draft preview snapshot resolution with strict non-cacheable headers")
public class StorefrontPreviewController {

    private final StorefrontPreviewService previewService;

    public StorefrontPreviewController(StorefrontPreviewService previewService) {
        this.previewService = Objects.requireNonNull(previewService, "previewService must not be null");
    }

    @PostMapping("/resolve")
    @Operation(summary = "Resolve an authorized saved draft preview snapshot from a signed X-Preview-Token")
    public ResponseEntity<StorefrontPreviewSnapshotResponse> resolvePreview(
            HttpServletRequest request,
            @RequestHeader(value = StorefrontPreviewService.HEADER_PREVIEW_TOKEN, required = false)
                    String previewToken) {
        StorefrontPreviewSnapshotResponse snapshot = previewService.resolvePreview(request, previewToken);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("X-Robots-Tag", "noindex, nofollow")
                .header("Referrer-Policy", "no-referrer")
                .header(HttpHeaders.VARY, "Host, X-Preview-Token")
                .body(snapshot);
    }
}
