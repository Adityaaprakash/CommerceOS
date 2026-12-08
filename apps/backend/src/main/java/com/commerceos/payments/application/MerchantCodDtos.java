package com.commerceos.payments.application;

import com.commerceos.payments.application.CodCollectionPort.CodCollectionDetail;
import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.CodCollectionSource;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** OpenAPI-safe request and response DTOs for merchant COD collection and reconciliation APIs. */
public final class MerchantCodDtos {

    private MerchantCodDtos() {}

    @Schema(description = "Request to record customer cash collection for an eligible COD order.")
    public record RecordCodCollectionRequest(
            @NotNull(message = "collectedAmountPaise is required.")
            @Min(value = 1, message = "collectedAmountPaise must be greater than zero.")
            @Max(value = CodCollection.MAX_SAFE_PAISE, message = "collectedAmountPaise exceeds safe monetary limits.")
            Long collectedAmountPaise,

            @NotBlank(message = "currency is required.")
            @Pattern(regexp = "INR", message = "Only INR currency is supported.")
            String currency,

            @NotNull(message = "collectionSource is required.")
            CodCollectionSource collectionSource,

            @NotBlank(message = "collectionEvidence is required.")
            @Size(max = 255, message = "collectionEvidence cannot exceed 255 characters.")
            String collectionEvidence,

            @Schema(description = "Optional historical UTC cash collection timestamp; defaults to database clock.")
            Instant collectedAt) {}

    @Schema(description = "Request to reconcile a previously COLLECTED COD ledger entry with bank remittance proof.")
    public record ReconcileCodCollectionRequest(
            @NotNull(message = "reconciledAmountPaise is required.")
            @Min(value = 1, message = "reconciledAmountPaise must be greater than zero.")
            @Max(value = CodCollection.MAX_SAFE_PAISE, message = "reconciledAmountPaise exceeds safe monetary limits.")
            Long reconciledAmountPaise,

            @NotBlank(message = "currency is required.")
            @Pattern(regexp = "INR", message = "Only INR currency is supported.")
            String currency,

            @NotBlank(message = "remittanceRef is required.")
            @Size(max = 128, message = "remittanceRef cannot exceed 128 characters.")
            String remittanceRef,

            @Schema(description = "Optional UTC settlement timestamp; defaults to database clock.")
            Instant reconciledAt) {}

    @Schema(description = "Sanitized merchant view of a tenant-scoped COD financial collection obligation.")
    public record MerchantCodCollectionView(
            UUID codCollectionId,
            UUID orderId,
            CodCollectionStatus status,
            long expectedAmountPaise,
            Long collectedAmountPaise,
            String currency,
            CodCollectionSource collectionSource,
            String collectionEvidence,
            Instant collectedAt,
            String collectedBySummary,
            String remittanceRef,
            Instant reconciledAt,
            String reconciledBySummary,
            String failureReason,
            String returnReason,
            Instant createdAt,
            Instant updatedAt,
            boolean idempotentReplay) {

        public static MerchantCodCollectionView from(CodCollectionDetail detail, boolean idempotentReplay) {
            return new MerchantCodCollectionView(
                    detail.id(),
                    detail.orderId(),
                    detail.status(),
                    detail.expectedAmountPaise(),
                    detail.collectedAmountPaise(),
                    detail.currency(),
                    detail.collectionSource(),
                    sanitizeOptional(detail.collectionEvidence(), CodCollection.MAX_EVIDENCE_LENGTH),
                    detail.collectedAt(),
                    sanitizeOptional(detail.collectedBy(), CodCollection.MAX_ACTOR_LENGTH),
                    sanitizeOptional(detail.remittanceRef(), CodCollection.MAX_REMITTANCE_LENGTH),
                    detail.reconciledAt(),
                    sanitizeOptional(detail.reconciledBy(), CodCollection.MAX_ACTOR_LENGTH),
                    sanitizeOptional(detail.failureReason(), CodCollection.MAX_REASON_LENGTH),
                    sanitizeOptional(detail.returnReason(), CodCollection.MAX_REASON_LENGTH),
                    detail.createdAt(),
                    detail.updatedAt(),
                    idempotentReplay);
        }

        private static String sanitizeOptional(String raw, int maxLen) {
            return raw == null ? null : SafeMetadataSanitizer.sanitizeSummary(raw, maxLen);
        }
    }

    @Schema(description = "Keyset cursor paginated merchant COD collection ledger list.")
    public record MerchantCodCollectionPageResponse(
            List<MerchantCodCollectionView> items, String nextCursor, boolean hasMore) {}
}
