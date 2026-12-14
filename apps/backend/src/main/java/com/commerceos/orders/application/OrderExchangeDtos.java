package com.commerceos.orders.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.orders.domain.ExchangeStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** API-safe request and response contracts for equal-price exchanges and replacement orders. */
public final class OrderExchangeDtos {

    private OrderExchangeDtos() {}

    public record CreateExchangeRequest(
            @NotNull(message = "returnItemId is required.") UUID returnItemId,

            @NotNull(message = "targetVariantId is required.")
            UUID targetVariantId,

            @Positive(message = "quantity must be positive when provided.")
            Integer quantity,

            List<@Valid AddonSelectionInput> addonSelections) {}

    public record ExchangeResponse(
            UUID id,
            UUID returnRequestId,
            UUID returnItemId,
            UUID returnResolutionObligationId,
            UUID originalOrderId,
            UUID originalOrderItemId,
            UUID replacementOrderId,
            String replacementOrderDisplayNumber,
            UUID sourceVariantId,
            UUID targetVariantId,
            int quantity,
            ExchangeStatus status,
            boolean fallbackRecommended,
            boolean refundFallbackPending,
            String fallbackReason,
            boolean idempotentReplay,
            Instant createdAt,
            Instant updatedAt) {}
}
