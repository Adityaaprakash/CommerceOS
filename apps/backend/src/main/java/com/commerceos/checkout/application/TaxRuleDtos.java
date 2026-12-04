package com.commerceos.checkout.application;

import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.domain.TaxRuleStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 request and response DTOs for merchant India GST tax rules ({@code /api/v1/merchant/tax-rules}).
 */
public final class TaxRuleDtos {

    private TaxRuleDtos() {}

    @Schema(description = "Request to create a tenant-scoped India GST tax rule.")
    public record CreateTaxRuleRequest(
            @NotNull(message = "Tax class is required.") ProductTaxClass taxClass,

            @Size(max = 8, message = "HSN code must be 4, 6, or 8 digits.")
            String hsnCode,

            Long minUnitPricePaise,
            Long maxUnitPricePaise,

            @NotNull(message = "GST rate in basis points is required.")
            Integer gstRateBps,

            @NotNull(message = "Effective start timestamp is required.")
            Instant effectiveFrom,

            Instant effectiveTo,
            TaxRuleStatus status) {}

    @Schema(description = "Partial update or lifecycle transition request for a tax rule (requires If-Match).")
    public record UpdateTaxRuleRequest(
            ProductTaxClass taxClass,

            @Size(max = 8, message = "HSN code must be 4, 6, or 8 digits.")
            String hsnCode,

            Boolean clearHsnCode,
            Long minUnitPricePaise,
            Long maxUnitPricePaise,
            Boolean clearMaxUnitPricePaise,
            Integer gstRateBps,
            Instant effectiveFrom,
            Instant effectiveTo,
            Boolean clearEffectiveTo,
            TaxRuleStatus status) {}

    @Schema(description = "Tenant-scoped GST tax rule representation.")
    public record TaxRuleResponse(
            UUID id,
            ProductTaxClass taxClass,
            String hsnCode,
            long minUnitPricePaise,
            Long maxUnitPricePaise,
            int gstRateBps,
            Instant effectiveFrom,
            Instant effectiveTo,
            TaxRuleStatus status,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset-paginated list of tenant-scoped GST tax rules.")
    public record TaxRulePageResponse(List<TaxRuleResponse> items, String nextCursor, boolean hasMore) {}
}
