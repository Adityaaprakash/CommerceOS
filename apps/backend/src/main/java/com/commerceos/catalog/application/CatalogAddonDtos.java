package com.commerceos.catalog.application;

import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.TextCharacterClass;
import com.commerceos.shared.money.Money;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * OpenAPI 3.1 DTOs and application contracts for domain-neutral generic add-on definitions,
 * constrained product bindings, and server-side customization validation per BR-CAT-03.
 */
public final class CatalogAddonDtos {

    private CatalogAddonDtos() {}

    @Schema(description = "Discriminated structured validation schema matching the add-on definition type.")
    public record AddonValidationSchemaDto(
            @Schema(description = "Minimum grapheme clusters (TEXT only, default 1).")
            Integer minGraphemes,

            @Schema(description = "Maximum grapheme clusters (TEXT only, 1..20, default 20).")
            Integer maxGraphemes,

            @Schema(description = "Approved closed character class allowlist (TEXT only).")
            TextCharacterClass characterClass,

            @Schema(description = "Whether ASCII lowercase letters fold to uppercase before validation (TEXT only).")
            Boolean uppercaseFold,

            @Schema(description = "Minimum ASCII digit count (NUMBER only, 1..2, default 1).")
            Integer minDigits,

            @Schema(description = "Maximum ASCII digit count (NUMBER only, 1..2, default 2).")
            Integer maxDigits) {}

    @Schema(description = "Request to create a tenant-scoped generic add-on definition.")
    public record CreateAddonRequest(
            @NotBlank(message = "Add-on code is required.")
            @Size(max = 64, message = "Add-on code must not exceed 64 characters.")
            String code,

            @NotNull(message = "Add-on type is required.") AddonType type,

            @NotBlank(message = "Add-on label is required.")
            @Size(max = 120, message = "Add-on label must not exceed 120 characters.")
            String label,

            @NotNull(message = "Add-on pricePaise is required.")
            Long pricePaise,

            String currency,

            @Valid AddonValidationSchemaDto validationSchema,

            UUID componentVariantId,

            Boolean active) {}

    @Schema(description = "Partial update request for an add-on definition (requires If-Match; code & type immutable).")
    public record UpdateAddonRequest(
            @Size(max = 120, message = "Add-on label must not exceed 120 characters.")
            String label,

            Long pricePaise,

            @Valid AddonValidationSchemaDto validationSchema,

            UUID componentVariantId,

            Boolean active) {}

    @Schema(description = "Merchant representation of a tenant-scoped add-on definition.")
    public record AddonDefinitionResponse(
            UUID id,
            String code,
            AddonType type,
            String label,
            long pricePaise,
            String currency,
            AddonValidationSchemaDto validationSchema,
            UUID componentVariantId,
            String componentSku,
            boolean active,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset-paginated list of tenant-scoped add-on definitions.")
    public record AddonPageResponse(List<AddonDefinitionResponse> items, String nextCursor, boolean hasMore) {}

    @Schema(description = "Constrained product-level binding overrides that may narrow definition rules.")
    public record ProductAddonConstraintsDto(
            Boolean required,
            Integer maxGraphemesOverride,
            TextCharacterClass characterClassOverride,
            Integer minDigitsOverride,
            Integer maxDigitsOverride) {}

    @Schema(description = "Single product add-on binding entry within an ordered replacement request.")
    public record ProductAddonBindingRequest(
            @NotNull(message = "Add-on identifier is required.")
            UUID addonId,

            @Valid ProductAddonConstraintsDto constraints) {}

    @Schema(description = "Atomic ordered replacement request for all add-ons bound to a product.")
    public record ReplaceProductAddonsRequest(
            @NotNull(message = "Add-on bindings list is required.")
            @Size(max = 20, message = "At most 20 add-ons may be bound to a single product.")
            List<@Valid ProductAddonBindingRequest> bindings) {}

    @Schema(description = "Merchant view of a product-bound add-on and effective component metadata.")
    public record ProductAddonBindingResponse(
            UUID bindingId,
            UUID addonId,
            String code,
            AddonType type,
            String label,
            long pricePaise,
            String currency,
            boolean active,
            UUID componentVariantId,
            String componentSku,
            boolean componentAvailable,
            ProductAddonConstraintsDto constraints,
            int position) {}

    @Schema(description = "All add-ons bound to a product along with the current product ETag version.")
    public record ProductAddonsResponse(
            UUID productId, long productVersion, List<ProductAddonBindingResponse> bindings) {}

    /**
     * Client customization selection input. String deserialization strictly forbids non-string
     * JSON numbers/booleans so numeric values like {@code "07"} keep exact string semantics.
     */
    public record AddonSelectionInput(
            @NotNull(message = "Add-on identifier is required.")
            UUID addonId,

            @JsonDeserialize(using = StrictJsonStringDeserializer.class)
            String inputValue) {}

    /**
     * Reusable server-side customization validation command for catalog/cart/checkout consumers.
     */
    public record ValidateProductConfigurationCommand(
            UUID tenantId,
            UUID productId,
            UUID variantId,
            List<AddonSelectionInput> selections,
            boolean requirePublishedProduct) {}

    public record NormalizedAddonSelection(
            UUID addonId,
            String code,
            AddonType type,
            String labelSnapshot,
            String normalizedValue,
            long pricePaise,
            String currency,
            UUID componentVariantId,
            String componentSku) {}

    public record ComponentRequirement(UUID componentVariantId, String sku, int quantity) {}

    public record ValidatedProductConfiguration(
            UUID tenantId,
            UUID productId,
            UUID variantId,
            String baseSku,
            Money baseUnitPrice,
            List<NormalizedAddonSelection> selections,
            Money addonTotalDelta,
            Money configuredUnitPrice,
            List<ComponentRequirement> componentRequirements,
            String configurationHash) {}
}
