package com.commerceos.checkout.application;

import com.commerceos.checkout.domain.ShippingRatePolicy.Method;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Merchant API contract for data-only shipping-zone configuration. */
public final class ShippingZoneDtos {
    private ShippingZoneDtos() {}

    public record CreateShippingZoneRequest(
            @NotBlank @Size(max = 120) String name,
            @NotNull JsonNode postalRules,
            @NotNull Method method,
            @NotNull JsonNode rateRules,
            JsonNode codRules,
            Boolean active) {}

    public record UpdateShippingZoneRequest(
            @Size(max = 120) String name,
            JsonNode postalRules,
            Method method,
            JsonNode rateRules,
            JsonNode codRules,
            Boolean active) {}

    public record ShippingZoneResponse(
            UUID id,
            String name,
            JsonNode postalRules,
            Method method,
            JsonNode rateRules,
            JsonNode codRules,
            boolean active,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    public record ShippingZonePageResponse(List<ShippingZoneResponse> items, String nextCursor, boolean hasMore) {}
}
