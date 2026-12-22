package com.commerceos.orders.application;

import com.commerceos.orders.domain.ReturnReason;
import com.commerceos.orders.domain.ReturnRequestStatus;
import com.commerceos.orders.domain.ReturnResolution;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** API-safe request and response types for the post-delivery return lifecycle. */
public final class OrderReturnDtos {
    private OrderReturnDtos() {}

    public record ReturnLineRequest(
            @NotNull UUID orderItemId, @Positive int quantity) {}

    public record CreateReturnRequest(
            @NotNull ReturnReason reason,
            @NotNull ReturnResolution requestedResolution,
            @NotEmpty List<@Valid ReturnLineRequest> items) {}

    public record ReviewReturnRequest(@NotBlank String reason) {}

    public record ReceiveReturnRequest(
            @NotNull UUID returnItemId,
            @NotNull UUID stockLocationId,
            @Positive int quantity,
            @NotBlank String operationKey) {}

    public record InspectReturnRequest(
            @NotNull UUID returnItemId,
            @NotNull UUID stockLocationId,
            int restockQuantity,
            int quarantineQuantity,
            @NotBlank String reason,
            @NotBlank String operationKey) {}

    public record ReturnLineView(
            UUID id,
            UUID orderItemId,
            int requestedQuantity,
            int approvedQuantity,
            int receivedQuantity,
            int inspectedQuantity,
            int restockQuantity,
            int quarantineQuantity) {}

    public record InitiateReturnEvidenceRequest(
            @NotBlank String contentType, @Positive long sizeBytes) {}

    public record ReturnEvidenceUploadResponse(
            UUID evidenceId,
            String method,
            String url,
            Map<String, String> formFields,
            Map<String, String> requiredHeaders,
            long maxBytes,
            Instant expiresAt) {}

    public record ReturnEvidenceDownloadResponse(String url, Instant expiresAt) {}

    /** Customer-safe persisted evidence metadata; never exposes storage keys, hashes or scanner internals. */
    public record ReturnEvidenceView(
            UUID id, String contentType, long sizeBytes, String status, boolean downloadable, Instant createdAt) {}

    public record ReturnResponse(
            UUID id,
            UUID orderId,
            ReturnReason reason,
            ReturnResolution requestedResolution,
            ReturnRequestStatus status,
            List<ReturnLineView> items,
            String resolutionReference,
            boolean idempotentReplay,
            Instant createdAt,
            Instant updatedAt,
            List<ReturnEvidenceView> evidence) {}
}
