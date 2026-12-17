package com.commerceos.platformops.api.web;

import com.commerceos.platformops.application.MerchantExportDtos.CreateMerchantExportRequest;
import com.commerceos.platformops.application.MerchantExportDtos.MerchantExportDownloadResponse;
import com.commerceos.platformops.application.MerchantExportDtos.MerchantExportJobResponse;
import com.commerceos.platformops.application.MerchantExportDtos.MerchantExportPageResponse;
import com.commerceos.platformops.application.MerchantExportService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.net.URI;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * RBAC- and Step-Up-MFA-enforced merchant REST endpoints for asynchronous formula-safe CSV export
 * jobs under {@code /api/v1/merchant/exports}.
 */
@RestController
@RequestMapping("/api/v1/merchant/exports")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Exports",
        description = "Asynchronous formula-safe merchant CSV export jobs (SALES, INVENTORY, TAX)")
public class MerchantExportController {

    private final MerchantExportService exportService;

    public MerchantExportController(MerchantExportService exportService) {
        this.exportService = Objects.requireNonNull(exportService, "exportService must not be null");
    }

    @PostMapping
    @Operation(
            summary =
                    "Schedule an asynchronous formula-safe merchant CSV export job (FINANCE_EXPORT + fresh Step-Up MFA + Idempotency-Key)")
    public ResponseEntity<MerchantExportJobResponse> createExportJob(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @RequestBody CreateMerchantExportRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantExportJobResponse response =
                exportService.createExportJob(actor, activeTenantId, idempotencyKey, request);
        URI location = URI.create("/api/v1/merchant/exports/" + response.id());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .location(location)
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    @GetMapping
    @Operation(summary = "List asynchronous merchant CSV export jobs with keyset cursor pagination (FINANCE_EXPORT)")
    public ResponseEntity<MerchantExportPageResponse> listExportJobs(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(description = "Optional export category filter: SALES, INVENTORY, or TAX")
                    @RequestParam(value = "type", required = false)
                    String type,
            @Parameter(
                            description =
                                    "Optional export status filter: PENDING, PROCESSING, RETRY_PENDING, READY, FAILED, or EXPIRED")
                    @RequestParam(value = "status", required = false)
                    String status,
            @Parameter(description = "Opaque HMAC-signed keyset pagination cursor")
                    @RequestParam(value = "cursor", required = false)
                    String cursor,
            @Parameter(description = "Page size (default 20, max 100)") @RequestParam(value = "limit", required = false)
                    Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantExportPageResponse response =
                exportService.listExportJobs(actor, activeTenantId, type, status, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/{exportId}")
    @Operation(summary = "Retrieve asynchronous merchant CSV export job status and artifact metadata (FINANCE_EXPORT)")
    public ResponseEntity<MerchantExportJobResponse> getExportJob(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable("exportId") UUID exportId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantExportJobResponse response = exportService.getExportJob(actor, activeTenantId, exportId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/{exportId}/download")
    @Operation(
            summary =
                    "Issue a short-lived private signed download URL for a READY non-expired CSV export (FINANCE_EXPORT + fresh Step-Up MFA)")
    public ResponseEntity<MerchantExportDownloadResponse> downloadExport(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable("exportId") UUID exportId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantExportDownloadResponse response = exportService.getExportDownload(actor, activeTenantId, exportId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
