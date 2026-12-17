package com.commerceos.platformops.application;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Public REST contract DTOs for asynchronous formula-safe merchant CSV export jobs under
 * {@code /api/v1/merchant/exports}.
 */
public final class MerchantExportDtos {

    private MerchantExportDtos() {}

    @Schema(description = "Asynchronous merchant CSV export job creation request (SALES, INVENTORY, TAX)")
    public record CreateMerchantExportRequest(
            @Schema(description = "Authoritative export category: SALES, INVENTORY, or TAX", example = "SALES")
            String type,

            @Schema(description = "Inclusive reporting start date (YYYY-MM-DD) for SALES and TAX exports")
            LocalDate startDate,

            @Schema(description = "Inclusive reporting end date (YYYY-MM-DD) for SALES and TAX exports")
            LocalDate endDate,

            @Schema(description = "Reporting timezone: UTC (default) or Asia/Kolkata", example = "Asia/Kolkata")
            String timezone,

            @Schema(description = "Optional stock location filter for INVENTORY exports")
            UUID locationId,

            @Schema(description = "Optional low-stock filter for INVENTORY exports")
            Boolean lowStockOnly) {}

    @Schema(description = "Validated immutable filter snapshot captured on an export job")
    public record MerchantExportFiltersView(
            LocalDate startDate, LocalDate endDate, String timezone, UUID locationId, Boolean lowStockOnly) {}

    @Schema(description = "Sanitized status and artifact availability representation of a merchant export job")
    public record MerchantExportJobResponse(
            UUID id,
            UUID tenantId,
            UUID requesterId,
            String type,
            String status,
            MerchantExportFiltersView filters,
            int attemptCount,
            Instant snapshotAt,
            boolean artifactAvailable,
            String fileName,
            String contentType,
            Integer rowCount,
            Long fileSizeBytes,
            String checksumSha256,
            Instant expiresAt,
            String safeError,
            Instant requestedAt,
            Instant startedAt,
            Instant completedAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset cursor-paginated page of merchant export jobs")
    public record MerchantExportPageResponse(
            List<MerchantExportJobResponse> items, String nextCursor, boolean hasMore) {}

    @Schema(
            description =
                    "Short-lived private signed download authorization for a READY, non-expired CSV export artifact")
    public record MerchantExportDownloadResponse(
            UUID exportId,
            String type,
            String fileName,
            String contentType,
            Long fileSizeBytes,
            String checksumSha256,
            String downloadUrl,
            Instant downloadUrlExpiresAt,
            Instant artifactExpiresAt) {}
}
