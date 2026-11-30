package com.commerceos.platformops.application;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Immutable models and HTTP DTOs for dual-control temporary platform support grants.
 */
public final class SupportGrantModels {

    private SupportGrantModels() {}

    public enum SupportGrantStatus {
        PENDING_APPROVAL,
        APPROVED,
        REVOKED
    }

    public record SupportGrantRecord(
            UUID id,
            UUID operatorId,
            UUID targetTenantId,
            String ticketRef,
            String reason,
            Set<SupportScope> scopes,
            SupportGrantStatus status,
            UUID requestedBy,
            UUID approvedBy,
            Instant approvedAt,
            Instant expiresAt,
            UUID revokedBy,
            Instant revokedAt,
            String revocationReason,
            Instant createdAt,
            Instant updatedAt) {

        public boolean isActiveAt(Instant now) {
            return status == SupportGrantStatus.APPROVED && revokedAt == null && now.isBefore(expiresAt);
        }

        public SupportGrantSummary toSummary(Instant now) {
            List<SupportScope> sortedScopes =
                    scopes.stream().sorted(Comparator.comparing(Enum::name)).toList();
            return new SupportGrantSummary(
                    id,
                    operatorId,
                    targetTenantId,
                    ticketRef,
                    reason,
                    sortedScopes,
                    status,
                    requestedBy,
                    approvedBy,
                    approvedAt,
                    expiresAt,
                    revokedBy,
                    revokedAt,
                    !now.isBefore(expiresAt),
                    createdAt);
        }
    }

    @Schema(description = "Temporary scoped platform support grant summary.")
    public record SupportGrantSummary(
            UUID grantId,
            UUID operatorId,
            UUID targetTenantId,
            String ticketRef,
            String reason,
            List<SupportScope> scopes,
            SupportGrantStatus status,
            UUID requestedBy,
            UUID approvedBy,
            Instant approvedAt,
            Instant expiresAt,
            UUID revokedBy,
            Instant revokedAt,
            boolean expired,
            Instant createdAt) {}

    @Schema(description = "Request to initiate a temporary scoped support grant (<= 60 minutes).")
    public record CreateSupportGrantRequest(
            UUID operatorId,

            @NotNull(message = "targetTenantId is required") UUID targetTenantId,

            @NotBlank(message = "ticketRef is required")
            @Size(min = 2, max = 64, message = "ticketRef must be between 2 and 64 characters")
            String ticketRef,

            @NotBlank(message = "reason is required")
            @Size(min = 5, max = 500, message = "reason must be between 5 and 500 characters")
            String reason,

            @NotEmpty(message = "At least one support scope is required")
            @Size(max = 6, message = "At most 6 support scopes allowed")
            List<String> scopes,

            Integer durationMinutes) {}

    @Schema(description = "Optional reason when revoking a support grant.")
    public record RevokeSupportGrantRequest(
            @Size(max = 255, message = "reason exceeds maximum length")
            String reason) {}

    @Schema(description = "Support grant collection response.")
    public record SupportGrantListResponse(List<SupportGrantSummary> grants) {}
}
