package com.commerceos.platformops.api.web;

import com.commerceos.platformops.application.SupportGrantModels.CreateSupportGrantRequest;
import com.commerceos.platformops.application.SupportGrantModels.RevokeSupportGrantRequest;
import com.commerceos.platformops.application.SupportGrantModels.SupportGrantListResponse;
import com.commerceos.platformops.application.SupportGrantModels.SupportGrantSummary;
import com.commerceos.platformops.application.SupportGrantService;
import com.commerceos.shared.security.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Platform-only endpoints under {@code /api/v1/platform/support-grants} for requesting,
 * approving (dual-control), revoking, and inspecting scoped temporary support grants.
 */
@RestController
@RequestMapping("/api/v1/platform/support-grants")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Platform Support Grants", description = "Dual-control time-bounded platform support grant workflows")
public class SupportGrantController {

    private final SupportGrantService supportGrantService;

    public SupportGrantController(SupportGrantService supportGrantService) {
        this.supportGrantService = Objects.requireNonNull(supportGrantService, "supportGrantService must not be null");
    }

    @GetMapping
    @Operation(summary = "List support grants (optionally filtered by target tenant)")
    public ResponseEntity<SupportGrantListResponse> listGrants(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestParam(value = "tenantId", required = false) UUID tenantId) {
        SupportGrantListResponse body = new SupportGrantListResponse(supportGrantService.listGrants(actor, tenantId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping("/{grantId}")
    @Operation(summary = "Inspect a single temporary support grant by ID")
    public ResponseEntity<SupportGrantSummary> inspectGrant(
            @AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID grantId) {
        SupportGrantSummary grant = supportGrantService.inspectGrant(actor, grantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(grant);
    }

    @PostMapping
    @Operation(summary = "Request a temporary (<= 60 min) scoped support grant (requires step-up MFA)")
    public ResponseEntity<SupportGrantSummary> requestGrant(
            @AuthenticationPrincipal AuthenticatedActor actor, @Valid @RequestBody CreateSupportGrantRequest request) {
        SupportGrantSummary created = supportGrantService.requestSupportGrant(actor, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @PostMapping("/{grantId}/approve")
    @Operation(summary = "Approve a pending support grant by a second distinct platform operator (four-eyes)")
    public ResponseEntity<SupportGrantSummary> approveGrant(
            @AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID grantId) {
        SupportGrantSummary approved = supportGrantService.approveSupportGrant(actor, grantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(approved);
    }

    @PostMapping("/{grantId}/revoke")
    @Operation(summary = "Revoke an active or pending support grant immediately")
    public ResponseEntity<SupportGrantSummary> revokeGrant(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID grantId,
            @Valid @RequestBody(required = false) RevokeSupportGrantRequest request) {
        String reason = request != null ? request.reason() : null;
        SupportGrantSummary revoked = supportGrantService.revokeSupportGrant(actor, grantId, reason);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(revoked);
    }
}
