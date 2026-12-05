package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.application.CatalogAddonDtos.ComponentRequirement;
import com.commerceos.catalog.application.CatalogAddonDtos.NormalizedAddonSelection;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidateProductConfigurationCommand;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidatedProductConfiguration;
import com.commerceos.catalog.domain.AddonDefinition;
import com.commerceos.catalog.domain.AddonInputPolicy;
import com.commerceos.catalog.domain.AddonInputPolicy.CanonicalSelectionEntry;
import com.commerceos.catalog.domain.AddonTextSanitizer;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.AddonValidationSchema.NumberAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.TextAddonSchema;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductAddonConstraints;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository.BoundAddonDetail;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Reusable server-side product customization validator, canonicalizer, and price-delta calculator
 * exported cleanly in {@code catalog :: application} for storefront validation and future inventory,
 * cart, pricing, and order modules without persisting stock reservations or order snapshots.
 */
@Service
public class ProductCustomizationService {

    private final ProductJdbcRepository productRepository;
    private final ProductVariantJdbcRepository variantRepository;
    private final AddonJdbcRepository addonRepository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ProductCustomizationService(
            ProductJdbcRepository productRepository,
            ProductVariantJdbcRepository variantRepository,
            AddonJdbcRepository addonRepository,
            TenantTransactionExecutor tenantTxExecutor) {
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.variantRepository = Objects.requireNonNull(variantRepository, "variantRepository must not be null");
        this.addonRepository = Objects.requireNonNull(addonRepository, "addonRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public ValidatedProductConfiguration validateConfiguration(ValidateProductConfigurationCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID productId = Objects.requireNonNull(command.productId(), "productId must not be null");
        UUID variantId = Objects.requireNonNull(command.variantId(), "variantId must not be null");
        List<AddonSelectionInput> rawSelections = command.selections() == null ? List.of() : command.selections();
        preValidateSelectionList(rawSelections);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Product product = productRepository
                    .findById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            assertProductAvailable(product, command.requirePublishedProduct());

            ProductVariant variant = variantRepository
                    .findByProductAndId(tenantId, productId, variantId)
                    .orElseThrow(() -> CommerceOsException.validationFailed(
                            "Variant does not belong to the specified product.",
                            List.of(new FieldViolation("/variantId", "Variant was not found.", "VARIANT_NOT_FOUND"))));
            assertVariantAvailable(variant);

            List<BoundAddonDetail> boundDetails = addonRepository.findBoundAddonsWithDetails(tenantId, productId);
            return validateWithLoadedData(tenantId, productId, variant, rawSelections, boundDetails);
        });
    }

    public ValidatedProductConfiguration validateVariantConfiguration(
            UUID tenantId, UUID variantId, List<AddonSelectionInput> selections, boolean requirePublishedProduct) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        List<AddonSelectionInput> rawSelections = selections == null ? List.of() : selections;
        preValidateSelectionList(rawSelections);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            ProductVariant variant = variantRepository
                    .findById(tenantId, variantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product variant was not found."));
            Product product = productRepository
                    .findById(tenantId, variant.productId())
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            assertProductAvailable(product, requirePublishedProduct);
            assertVariantAvailable(variant);
            List<BoundAddonDetail> boundDetails = addonRepository.findBoundAddonsWithDetails(tenantId, product.id());
            return validateWithLoadedData(tenantId, product.id(), variant, rawSelections, boundDetails);
        });
    }

    public record BestEffortLineResolution(
            UUID variantId,
            boolean valid,
            String reasonCode,
            Product product,
            ProductVariant variant,
            ValidatedProductConfiguration configuration) {}

    public List<BestEffortLineResolution> resolveConfigurationsBestEffort(
            UUID tenantId, List<CatalogReadFacade.VariantConfigurationQuery> queries, boolean requirePublishedProduct) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (queries == null || queries.isEmpty()) {
            return List.of();
        }
        List<UUID> distinctVariantIds = queries.stream()
                .map(CatalogReadFacade.VariantConfigurationQuery::variantId)
                .distinct()
                .toList();
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Map<UUID, ProductVariant> variants =
                    variantRepository.findByIdsWithoutOptions(tenantId, distinctVariantIds);
            List<UUID> distinctProductIds = variants.values().stream()
                    .map(ProductVariant::productId)
                    .distinct()
                    .toList();
            Map<UUID, Product> products = productRepository.findByIds(tenantId, distinctProductIds);
            Map<UUID, List<BoundAddonDetail>> boundByProduct =
                    addonRepository.findBoundAddonsWithDetailsByProductIds(tenantId, distinctProductIds);

            List<BestEffortLineResolution> out = new ArrayList<>(queries.size());
            for (CatalogReadFacade.VariantConfigurationQuery q : queries) {
                ProductVariant variant = variants.get(q.variantId());
                if (variant == null) {
                    out.add(new BestEffortLineResolution(
                            q.variantId(), false, "VARIANT_UNAVAILABLE", null, null, null));
                    continue;
                }
                Product product = products.get(variant.productId());
                if (product == null
                        || product.status() == ProductStatus.ARCHIVED
                        || (requirePublishedProduct && product.status() != ProductStatus.PUBLISHED)) {
                    out.add(new BestEffortLineResolution(
                            q.variantId(), false, "PRODUCT_UNAVAILABLE", product, variant, null));
                    continue;
                }
                try {
                    assertVariantAvailable(variant);
                } catch (CommerceOsException ex) {
                    out.add(new BestEffortLineResolution(
                            q.variantId(), false, "VARIANT_UNAVAILABLE", product, variant, null));
                    continue;
                }
                try {
                    List<AddonSelectionInput> raw = q.selections() == null ? List.of() : q.selections();
                    preValidateSelectionList(raw);
                    List<BoundAddonDetail> bound = boundByProduct.getOrDefault(product.id(), List.of());
                    ValidatedProductConfiguration cfg =
                            validateWithLoadedData(tenantId, product.id(), variant, raw, bound);
                    out.add(new BestEffortLineResolution(q.variantId(), true, null, product, variant, cfg));
                } catch (CommerceOsException ex) {
                    out.add(new BestEffortLineResolution(
                            q.variantId(), false, "CONFIGURATION_INVALID", product, variant, null));
                }
            }
            return List.copyOf(out);
        });
    }

    public record ValidatedProductWithRecord(Product product, ValidatedProductConfiguration configuration) {}

    /**
     * Batched configuration validation &amp; authoritative price resolution across multiple lines in one
     * tenant transaction (avoiding N+1 queries during pricing/cart/checkout evaluation).
     */
    public List<ValidatedProductWithRecord> validateConfigurationsBatch(
            UUID tenantId, List<ValidateProductConfigurationCommand> commands) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(commands, "commands must not be null");
        if (commands.isEmpty()) {
            return List.of();
        }
        for (ValidateProductConfigurationCommand command : commands) {
            Objects.requireNonNull(command, "command must not be null");
            if (!tenantId.equals(command.tenantId())) {
                throw CommerceOsException.forbidden("Cross-tenant product configuration request is rejected.");
            }
            Objects.requireNonNull(command.productId(), "productId must not be null");
            Objects.requireNonNull(command.variantId(), "variantId must not be null");
            preValidateSelectionList(command.selections() == null ? List.of() : command.selections());
        }

        List<UUID> distinctProductIds = commands.stream()
                .map(ValidateProductConfigurationCommand::productId)
                .distinct()
                .toList();
        List<UUID> distinctVariantIds = commands.stream()
                .map(ValidateProductConfigurationCommand::variantId)
                .distinct()
                .toList();

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Map<UUID, Product> products = productRepository.findByIds(tenantId, distinctProductIds);
            Map<UUID, ProductVariant> variants =
                    variantRepository.findByIdsWithoutOptions(tenantId, distinctVariantIds);
            Map<UUID, List<BoundAddonDetail>> boundByProduct =
                    addonRepository.findBoundAddonsWithDetailsByProductIds(tenantId, distinctProductIds);

            List<ValidatedProductWithRecord> results = new ArrayList<>(commands.size());
            for (ValidateProductConfigurationCommand command : commands) {
                Product product = products.get(command.productId());
                if (product == null) {
                    throw CommerceOsException.notFound("Product was not found.");
                }
                assertProductAvailable(product, command.requirePublishedProduct());

                ProductVariant variant = variants.get(command.variantId());
                if (variant == null || !variant.productId().equals(product.id())) {
                    throw CommerceOsException.validationFailed(
                            "Variant does not belong to the specified product.",
                            List.of(new FieldViolation("/variantId", "Variant was not found.", "VARIANT_NOT_FOUND")));
                }
                assertVariantAvailable(variant);

                List<AddonSelectionInput> rawSelections =
                        command.selections() == null ? List.of() : command.selections();
                List<BoundAddonDetail> boundDetails = boundByProduct.getOrDefault(product.id(), List.of());
                ValidatedProductConfiguration validated =
                        validateWithLoadedData(tenantId, product.id(), variant, rawSelections, boundDetails);
                results.add(new ValidatedProductWithRecord(product, validated));
            }
            return List.copyOf(results);
        });
    }

    private static ValidatedProductConfiguration validateWithLoadedData(
            UUID tenantId,
            UUID productId,
            ProductVariant variant,
            List<AddonSelectionInput> rawSelections,
            List<BoundAddonDetail> boundDetails) {
        Map<UUID, BoundAddonDetail> boundByAddonId = new LinkedHashMap<>();
        for (BoundAddonDetail detail : boundDetails) {
            boundByAddonId.put(detail.definition().id(), detail);
        }

        List<NormalizedAddonSelection> normalized =
                validateAndNormalizeSelections(rawSelections, boundByAddonId, boundDetails);

        List<NormalizedAddonSelection> sorted = normalized.stream()
                .sorted(Comparator.comparing(NormalizedAddonSelection::addonId))
                .toList();

        return buildValidatedResult(tenantId, productId, variant, sorted);
    }

    private static void preValidateSelectionList(List<AddonSelectionInput> rawSelections) {
        List<FieldViolation> violations = new ArrayList<>();
        if (rawSelections.size() > AddonInputPolicy.MAX_ADDONS_PER_PRODUCT) {
            violations.add(new FieldViolation(
                    "/selections",
                    "Cannot select more than " + AddonInputPolicy.MAX_ADDONS_PER_PRODUCT + " add-ons.",
                    "MAX_ITEMS"));
        }
        Set<UUID> seen = new LinkedHashSet<>();
        for (int i = 0; i < rawSelections.size(); i++) {
            AddonSelectionInput input = rawSelections.get(i);
            if (input == null || input.addonId() == null) {
                violations.add(new FieldViolation(
                        "/selections/" + i + "/addonId", "Add-on identifier is required.", "REQUIRED"));
            } else if (!seen.add(input.addonId())) {
                violations.add(new FieldViolation(
                        "/selections/" + i + "/addonId",
                        "Duplicate selection for add-on " + input.addonId() + ".",
                        "DUPLICATE_ADDON_SELECTION"));
            }
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid add-on selection list.", violations);
        }
    }

    private static void assertProductAvailable(Product product, boolean requirePublishedProduct) {
        if (product.status() == ProductStatus.ARCHIVED) {
            throw CommerceOsException.validationFailed(
                    "Archived products cannot be configured.",
                    List.of(new FieldViolation("/productId", "Product is archived.", "PRODUCT_ARCHIVED")));
        }
        if (requirePublishedProduct && product.status() != ProductStatus.PUBLISHED) {
            throw CommerceOsException.validationFailed(
                    "Product is not published.",
                    List.of(new FieldViolation("/productId", "Product is not published.", "PRODUCT_NOT_PUBLISHED")));
        }
    }

    private static void assertVariantAvailable(ProductVariant variant) {
        if (!variant.active()
                || !Money.INR.equals(variant.currency())
                || variant.weightG() <= 0
                || variant.pricePaise() < 0L) {
            throw CommerceOsException.validationFailed(
                    "Selected variant is not active or eligible.",
                    List.of(new FieldViolation("/variantId", "Selected variant is unavailable.", "VARIANT_INACTIVE")));
        }
    }

    private static List<NormalizedAddonSelection> validateAndNormalizeSelections(
            List<AddonSelectionInput> rawSelections,
            Map<UUID, BoundAddonDetail> boundByAddonId,
            List<BoundAddonDetail> allBoundDetails) {
        List<FieldViolation> violations = new ArrayList<>();
        Set<UUID> selectedIds = new LinkedHashSet<>();
        List<NormalizedAddonSelection> results = new ArrayList<>(rawSelections.size());

        for (int i = 0; i < rawSelections.size(); i++) {
            AddonSelectionInput input = rawSelections.get(i);
            String ptr = "/selections/" + i;
            selectedIds.add(input.addonId());
            BoundAddonDetail bound = boundByAddonId.get(input.addonId());
            if (bound == null) {
                violations.add(new FieldViolation(
                        ptr + "/addonId",
                        "Selected add-on is not bound to this product.",
                        "ADDON_NOT_BOUND_TO_PRODUCT"));
                continue;
            }
            AddonDefinition def = bound.definition();
            if (!def.active()) {
                violations.add(new FieldViolation(
                        ptr + "/addonId", "Selected add-on '" + def.code() + "' is inactive.", "ADDON_INACTIVE"));
                continue;
            }
            NormalizedAddonSelection normalized =
                    validateSingleSelection(input, bound, ptr + "/inputValue", violations);
            if (normalized != null) {
                results.add(normalized);
            }
        }

        for (BoundAddonDetail detail : allBoundDetails) {
            if (detail.binding().constraints().required()) {
                AddonDefinition def = detail.definition();
                if (!def.active() || !CatalogAddonMapper.isComponentAvailable(detail)) {
                    violations.add(new FieldViolation(
                            "/selections",
                            "Required add-on '" + def.code() + "' is currently unavailable.",
                            "REQUIRED_ADDON_UNAVAILABLE"));
                } else if (!selectedIds.contains(def.id())) {
                    violations.add(new FieldViolation(
                            "/selections",
                            "Required add-on '" + def.code() + "' must be selected.",
                            "REQUIRED_ADDON_MISSING"));
                }
            }
        }

        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Product customization validation failed.", violations);
        }
        return results;
    }

    private static NormalizedAddonSelection validateSingleSelection(
            AddonSelectionInput input, BoundAddonDetail bound, String pointer, List<FieldViolation> violations) {
        AddonDefinition def = bound.definition();
        ProductAddonConstraints constraints = bound.binding().constraints();
        int initialCount = violations.size();

        String normalizedValue = switch (def.type()) {
            case TEXT -> {
                TextAddonSchema effectiveText = AddonInputPolicy.resolveEffectiveTextSchema(
                        (TextAddonSchema) def.validationSchema(), constraints);
                yield AddonTextSanitizer.normalizeAndValidate(
                        input.inputValue(),
                        effectiveText.minGraphemes(),
                        effectiveText.maxGraphemes(),
                        effectiveText.characterClass(),
                        effectiveText.uppercaseFold(),
                        pointer,
                        violations);
            }
            case NUMBER -> {
                NumberAddonSchema effectiveNum = AddonInputPolicy.resolveEffectiveNumberSchema(
                        (NumberAddonSchema) def.validationSchema(), constraints);
                yield AddonInputPolicy.validateNumberString(input.inputValue(), effectiveNum, pointer, violations);
            }
            case OPTION_COMPONENT -> validateComponentSelection(input.inputValue(), bound, pointer, violations);
        };

        if (violations.size() > initialCount) {
            return null;
        }
        UUID componentVariantId = def.type() == AddonType.OPTION_COMPONENT ? def.componentVariantId() : null;
        return new NormalizedAddonSelection(
                def.id(),
                def.code(),
                def.type(),
                def.label(),
                normalizedValue,
                def.pricePaise(),
                def.currency(),
                componentVariantId,
                CatalogAddonMapper.resolveEffectiveComponentSku(componentVariantId, bound));
    }

    private static String validateComponentSelection(
            String rawInput, BoundAddonDetail bound, String pointer, List<FieldViolation> violations) {
        AddonDefinition def = bound.definition();
        if (!CatalogAddonMapper.isComponentAvailable(bound)) {
            violations.add(new FieldViolation(
                    pointer,
                    "Component variant for add-on '" + def.code() + "' is unavailable.",
                    "COMPONENT_UNAVAILABLE"));
            return null;
        }
        if (rawInput != null && !rawInput.isEmpty()) {
            String trimmed = rawInput.trim();
            String expectedId = def.componentVariantId().toString();
            if (!trimmed.equals("SELECTED") && !trimmed.equals(expectedId)) {
                violations.add(new FieldViolation(
                        pointer,
                        "Component selection cannot substitute an arbitrary component reference.",
                        "INVALID_COMPONENT_SELECTION"));
                return null;
            }
        }
        return "SELECTED";
    }

    private static ValidatedProductConfiguration buildValidatedResult(
            UUID tenantId, UUID productId, ProductVariant baseVariant, List<NormalizedAddonSelection> sorted) {
        Money basePrice = Money.inr(baseVariant.pricePaise());
        long deltaPaise = 0L;
        List<CanonicalSelectionEntry> digestEntries = new ArrayList<>(sorted.size());
        Map<UUID, ComponentAccumulator> componentMap = new TreeMap<>();

        for (NormalizedAddonSelection item : sorted) {
            deltaPaise = AddonInputPolicy.checkedAddMonetaryUnit(deltaPaise, item.pricePaise(), "/selections")
                    .amountMinor();
            digestEntries.add(new CanonicalSelectionEntry(
                    item.addonId(), item.type(), item.normalizedValue(), item.componentVariantId()));
            if (item.componentVariantId() != null) {
                componentMap.compute(
                        item.componentVariantId(),
                        (id, acc) -> acc == null
                                ? new ComponentAccumulator(id, item.componentSku(), 1)
                                : new ComponentAccumulator(id, acc.sku(), acc.quantity() + 1));
            }
        }

        Money addonDelta = Money.inr(deltaPaise);
        Money configuredUnitPrice = AddonInputPolicy.checkedAddMonetaryUnit(
                basePrice.amountMinor(), addonDelta.amountMinor(), "/configuredUnitPrice");
        List<ComponentRequirement> components = componentMap.values().stream()
                .map(c -> new ComponentRequirement(c.id(), c.sku(), c.quantity()))
                .toList();
        String configHash = AddonInputPolicy.computeConfigurationHash(digestEntries);

        return new ValidatedProductConfiguration(
                tenantId,
                productId,
                baseVariant.id(),
                baseVariant.sku(),
                basePrice,
                sorted,
                addonDelta,
                configuredUnitPrice,
                components,
                configHash);
    }

    private record ComponentAccumulator(UUID id, String sku, int quantity) {}
}
