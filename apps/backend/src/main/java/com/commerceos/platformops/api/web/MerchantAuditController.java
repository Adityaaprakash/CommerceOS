package com.commerceos.platformops.api.web;

import com.commerceos.platformops.application.MerchantAuditDtos.MerchantAuditPageResponse;
import com.commerceos.platformops.application.MerchantAuditQueryService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Strictly read-only, tenant-scoped merchant audit log endpoints under
 * {@code /api/v1/merchant/audit-logs}. Never exposes {@code platform_audit_logs}.
 */
@RestController
@RequestMapping("/api/v1/merchant/audit-logs")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Audit",
        description = "Read-only tenant-scoped audit history with FULL vs. SCOPED RBAC visibility")
public class MerchantAuditController {

    private final MerchantAuditQueryService auditQueryService;

    public MerchantAuditController(MerchantAuditQueryService auditQueryService) {
        this.auditQueryService = Objects.requireNonNull(auditQueryService, "auditQueryService must not be null");
    }

    @GetMapping
    @Operation(
            summary =
                    "List tenant-scoped audit events with keyset cursor pagination (AUDIT_VIEW_FULL or AUDIT_VIEW_SCOPED)")
    public ResponseEntity<MerchantAuditPageResponse> listAuditLogs(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(description = "Inclusive ISO-8601 start timestamp (UTC/offset)")
                    @RequestParam(value = "from", required = false)
                    Instant from,
            @Parameter(description = "Inclusive ISO-8601 end timestamp (UTC/offset)")
                    @RequestParam(value = "to", required = false)
                    Instant to,
            @Parameter(description = "Exact uppercase audit action filter (e.g. STAFF_INVITATION_CREATED)")
                    @RequestParam(value = "action", required = false)
                    String action,
            @Parameter(description = "Exact actor identifier filter") @RequestParam(value = "actorId", required = false)
                    String actorId,
            @Parameter(description = "Resource prefix filter (e.g. membership: or order:)")
                    @RequestParam(value = "resource", required = false)
                    String resource,
            @Parameter(description = "Optional result filter: SUCCESS, FAILURE, or DENIED")
                    @RequestParam(value = "result", required = false)
                    String result,
            @Parameter(description = "Opaque HMAC-signed keyset pagination cursor")
                    @RequestParam(value = "cursor", required = false)
                    String cursor,
            @Parameter(description = "Page size (default 25, max 100)") @RequestParam(value = "limit", required = false)
                    Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantAuditPageResponse response = auditQueryService.listAuditLogs(
                actor, activeTenantId, from, to, action, actorId, resource, result, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
