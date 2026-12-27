package com.commerceos.platformops.application;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read-only OpenAPI 3.1 DTOs for tenant-scoped merchant audit history ({@code /api/v1/merchant/audit-logs}).
 * Exposes strictly allowlisted metadata fields and never returns raw {@code safe_diff} payloads or
 * internal platform identifiers.
 */
public final class MerchantAuditDtos {

    private MerchantAuditDtos() {}

    @Schema(description = "Sanitized, read-only tenant audit event summary")
    public record MerchantAuditEntryView(
            UUID id,
            Instant occurredAt,
            String action,
            String resource,
            String actorId,
            String actorType,
            String result,
            String correlationId,
            boolean supportAccessUsed,
            Map<String, String> summaryFields) {}

    @Schema(description = "Keyset cursor-paginated page of tenant-scoped audit events")
    public record MerchantAuditPageResponse(
            List<MerchantAuditEntryView> items, String nextCursor, boolean hasMore, String scope) {}
}
