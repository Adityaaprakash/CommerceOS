package com.commerceos.orders.application;

import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.orders.domain.OrderStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** API-safe cancellation request input and outcome views. */
public final class OrderCancellationDtos {
    private OrderCancellationDtos() {}

    public record CancellationLineRequest(
            @NotNull UUID orderItemId, @Positive int quantity) {}

    public record CreateCancellationRequest(@NotBlank String reason, List<@Valid CancellationLineRequest> items) {}

    public record ReviewCancellationRequest(@NotBlank String reason) {}

    public record CancellationLineView(UUID orderItemId, int quantity) {}

    public record CancellationResponse(
            UUID id,
            UUID orderId,
            CancellationRequestStatus status,
            OrderStatus orderStatus,
            List<CancellationLineView> items,
            boolean financialRecoveryPending,
            UUID financialRecoveryReference,
            boolean idempotentReplay,
            Instant createdAt,
            Instant resolvedAt) {}
}
