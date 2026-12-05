package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.application.CatalogAddonDtos.ComponentRequirement;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidatedProductConfiguration;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.ResolvedVariantConfigurationLine;
import com.commerceos.catalog.application.CatalogReadFacade.VariantConfigurationQuery;
import com.commerceos.checkout.application.CartDtos.CartCouponEvaluationSummary;
import com.commerceos.checkout.application.CartDtos.CartItemResponse;
import com.commerceos.checkout.application.CartDtos.CartResponse;
import com.commerceos.checkout.application.CartDtos.CartSelectionView;
import com.commerceos.checkout.application.CartDtos.CartWarningView;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationCommand;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationResult;
import com.commerceos.checkout.application.CouponEvaluator.CouponProbeContext;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingDiscountInput;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.domain.Cart;
import com.commerceos.checkout.domain.CartItem;
import com.commerceos.checkout.domain.CartMergePolicy.ComponentDemandUnit;
import com.commerceos.checkout.domain.CartStoredSelection;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PricingDomainModels.PricingLineResult;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.InventorySnapshot;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.security.ShopperCartLoginMergePort.CartMergeWarning;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantTaxSettings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Shared cart resolution, batched catalog/inventory availability validation, preview pricing, and
 * non-consuming coupon evaluation helper used by cart mutations, reads, and deterministic merge.
 */
@Component
class CartAssemblyHelper {

    private final CatalogReadFacade catalogReadFacade;
    private final InventoryReadFacade inventoryReadFacade;
    private final PricingCalculator pricingCalculator;
    private final CouponEvaluator couponEvaluator;
    private final TenantDirectory tenantDirectory;

    CartAssemblyHelper(
            CatalogReadFacade catalogReadFacade,
            InventoryReadFacade inventoryReadFacade,
            PricingCalculator pricingCalculator,
            CouponEvaluator couponEvaluator,
            TenantDirectory tenantDirectory) {
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.inventoryReadFacade = Objects.requireNonNull(inventoryReadFacade, "inventoryReadFacade must not be null");
        this.pricingCalculator = Objects.requireNonNull(pricingCalculator, "pricingCalculator must not be null");
        this.couponEvaluator = Objects.requireNonNull(couponEvaluator, "couponEvaluator must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
    }

    record ResolvedCartData(
            List<ResolvedVariantConfigurationLine> catalogLines, Map<UUID, InventorySnapshot> inventoryByVariant) {}

    ResolvedCartData resolveCatalogAndInventory(UUID tenantId, List<CartItem> items) {
        if (items == null || items.isEmpty()) {
            return new ResolvedCartData(List.of(), Map.of());
        }
        List<VariantConfigurationQuery> queries = items.stream()
                .map(i -> new VariantConfigurationQuery(i.variantId(), toSelectionInputs(i.configuration())))
                .toList();
        List<ResolvedVariantConfigurationLine> catalogLines =
                catalogReadFacade.resolveConfigurationsBestEffort(tenantId, queries, true);

        Set<UUID> requiredVariantIds = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            requiredVariantIds.add(items.get(i).variantId());
            ResolvedVariantConfigurationLine line = catalogLines.get(i);
            if (line.valid() && line.configuration() != null) {
                for (ComponentRequirement req : line.configuration().componentRequirements()) {
                    requiredVariantIds.add(req.componentVariantId());
                }
            }
        }
        Map<UUID, InventorySnapshot> inventory =
                inventoryReadFacade.findActiveInventoryByVariantIds(tenantId, requiredVariantIds);
        return new ResolvedCartData(catalogLines, inventory);
    }

    void assertAggregateStockAvailable(UUID tenantId, List<CartItem> proposedItems) {
        ResolvedCartData resolved = resolveCatalogAndInventory(tenantId, proposedItems);
        Map<UUID, Integer> totalDemand = new LinkedHashMap<>();
        for (int i = 0; i < proposedItems.size(); i++) {
            CartItem item = proposedItems.get(i);
            ResolvedVariantConfigurationLine line = resolved.catalogLines().get(i);
            if (!line.valid()) {
                // Skip unrelated stale items during stock summation so shoppers are not trapped
                // from modifying valid lines; target-line validity is enforced per-mutation.
                continue;
            }
            totalDemand.merge(item.variantId(), item.quantity(), Math::addExact);
            for (ComponentRequirement req : line.configuration().componentRequirements()) {
                int addQty = Math.multiplyExact(item.quantity(), req.quantity());
                totalDemand.merge(req.componentVariantId(), addQty, Math::addExact);
            }
        }
        for (Map.Entry<UUID, Integer> entry : totalDemand.entrySet()) {
            InventorySnapshot snap = resolved.inventoryByVariant().get(entry.getKey());
            int available = snap == null ? 0 : Math.max(0, snap.available());
            if (entry.getValue() > available) {
                throw CommerceOsException.of(
                        ApiErrorCode.STOCK_UNAVAILABLE,
                        "Requested quantity exceeds currently available stock (" + available + " available).");
            }
        }
    }

    static List<CartStoredSelection> toStoredSelections(ValidatedProductConfiguration cfg) {
        return cfg.selections().stream()
                .map(s -> new CartStoredSelection(
                        s.addonId(),
                        s.code(),
                        s.type(),
                        s.labelSnapshot(),
                        s.normalizedValue(),
                        s.componentVariantId()))
                .toList();
    }

    static List<AddonSelectionInput> toSelectionInputs(List<CartStoredSelection> stored) {
        if (stored == null || stored.isEmpty()) {
            return List.of();
        }
        return stored.stream()
                .map(s -> new AddonSelectionInput(s.addonId(), s.normalizedValue()))
                .toList();
    }

    static List<ComponentDemandUnit> toComponentDemandUnits(ValidatedProductConfiguration cfg) {
        if (cfg == null || cfg.componentRequirements().isEmpty()) {
            return List.of();
        }
        return cfg.componentRequirements().stream()
                .map(r -> new ComponentDemandUnit(r.componentVariantId(), r.quantity()))
                .toList();
    }

    CouponEvaluationResult tryEvaluateCouponForLines(
            UUID tenantId,
            String couponCode,
            UUID customerId,
            List<PricingLineCommand> pricingLines,
            Instant asOf,
            CouponProbeContext probeContext,
            boolean propagateFailure) {
        if (couponCode == null || couponCode.isBlank() || pricingLines.isEmpty()) {
            return null;
        }
        PricingCommand pricingCmd = new PricingCommand(
                tenantId,
                PricingCalculationMode.STOREFRONT_PREVIEW,
                pricingLines,
                customerId,
                null,
                null,
                PricingDiscountInput.none(),
                asOf);
        try {
            return couponEvaluator.evaluate(
                    new CouponEvaluationCommand(tenantId, couponCode, customerId, pricingCmd, asOf, probeContext));
        } catch (CommerceOsException ex) {
            if (propagateFailure) {
                throw ex;
            }
            return null;
        }
    }

    CartResponse buildEmptyCartResponse(UUID tenantId, Instant now) {
        String gstType = tenantDirectory
                .findTaxSettings(tenantId)
                .map(TenantTaxSettings::gstRegistrationType)
                .map(Enum::name)
                .orElse("UNREGISTERED");
        Money zero = Money.zeroInr();
        return new CartResponse(
                null,
                true,
                "EMPTY",
                0L,
                now,
                null,
                null,
                List.of(),
                0,
                zero,
                zero,
                zero,
                zero,
                gstType,
                PricingCalculationMode.STOREFRONT_PREVIEW.name(),
                false,
                List.of());
    }

    CartResponse buildCartResponse(
            Cart cart, List<CartItem> items, Instant asOf, List<CartMergeWarning> mergeWarnings) {
        UUID tenantId = cart.tenantId();
        ResolvedCartData resolved = resolveCatalogAndInventory(tenantId, items);

        List<CartWarningView> warnings = mapMergeWarnings(mergeWarnings);
        List<PricingLineCommand> pricingLines = new ArrayList<>();
        Map<UUID, Integer> aggregateDemand = new LinkedHashMap<>();
        collectValidLinesAndDemand(items, resolved, pricingLines, aggregateDemand, warnings);

        PricingEvaluationOutcome evalOutcome = evaluatePreviewPricing(tenantId, cart, pricingLines, asOf, warnings);
        Map<String, PricingLineResult> pricedByLineId = indexLinesById(evalOutcome.pricingResult());
        List<CartItemResponse> itemResponses =
                buildLineResponses(items, resolved, pricedByLineId, aggregateDemand, warnings);
        int totalUnits = items.stream().mapToInt(CartItem::quantity).sum();

        String gstType = resolveGstRegistrationName(tenantId, evalOutcome.pricingResult());
        PricingResult pr = evalOutcome.pricingResult();
        Money zero = Money.zeroInr();
        return new CartResponse(
                cart.id(),
                cart.isGuest(),
                cart.status().name(),
                cart.version(),
                cart.expiresAt(),
                cart.appliedCouponCode(),
                evalOutcome.couponSummary(),
                List.copyOf(itemResponses),
                totalUnits,
                pr != null ? pr.configuredMerchandiseSubtotal() : zero,
                pr != null ? pr.totalDiscount() : zero,
                pr != null ? pr.totalGst() : zero,
                pr != null ? pr.finalPayableAmount() : zero,
                gstType,
                PricingCalculationMode.STOREFRONT_PREVIEW.name(),
                false,
                List.copyOf(warnings));
    }

    private record PricingEvaluationOutcome(PricingResult pricingResult, CartCouponEvaluationSummary couponSummary) {}

    private static List<CartWarningView> mapMergeWarnings(List<CartMergeWarning> mergeWarnings) {
        List<CartWarningView> warnings = new ArrayList<>();
        if (mergeWarnings == null) {
            return warnings;
        }
        for (CartMergeWarning w : mergeWarnings) {
            warnings.add(new CartWarningView(
                    w.lineId(),
                    w.productId(),
                    w.variantId(),
                    w.reasonCode(),
                    w.requestedQuantity(),
                    w.retainedQuantity(),
                    w.message()));
        }
        return warnings;
    }

    private static void collectValidLinesAndDemand(
            List<CartItem> items,
            ResolvedCartData resolved,
            List<PricingLineCommand> pricingLines,
            Map<UUID, Integer> aggregateDemand,
            List<CartWarningView> warnings) {
        for (int i = 0; i < items.size(); i++) {
            CartItem item = items.get(i);
            ResolvedVariantConfigurationLine catLine = resolved.catalogLines().get(i);
            if (!catLine.valid()) {
                warnings.add(new CartWarningView(
                        item.id().toString(),
                        item.productId(),
                        item.variantId(),
                        catLine.reasonCode(),
                        item.quantity(),
                        0,
                        "Item in cart is no longer available (" + catLine.reasonCode() + ")."));
                continue;
            }
            pricingLines.add(new PricingLineCommand(
                    item.id().toString(),
                    catLine.product().id(),
                    item.variantId(),
                    item.quantity(),
                    toSelectionInputs(item.configuration())));
            aggregateDemand.merge(item.variantId(), item.quantity(), Math::addExact);
            for (ComponentRequirement req : catLine.configuration().componentRequirements()) {
                aggregateDemand.merge(
                        req.componentVariantId(), Math.multiplyExact(item.quantity(), req.quantity()), Math::addExact);
            }
        }
    }

    private PricingEvaluationOutcome evaluatePreviewPricing(
            UUID tenantId,
            Cart cart,
            List<PricingLineCommand> pricingLines,
            Instant asOf,
            List<CartWarningView> warnings) {
        if (pricingLines.isEmpty()) {
            CartCouponEvaluationSummary emptyCoupon = cart.appliedCouponCode() == null
                    ? null
                    : new CartCouponEvaluationSummary(
                            cart.appliedCouponCode(),
                            false,
                            null,
                            Money.zeroInr(),
                            Money.zeroInr(),
                            "Cart has no eligible items for the associated coupon.");
            return new PricingEvaluationOutcome(null, emptyCoupon);
        }

        PricingCommand previewCmd = new PricingCommand(
                tenantId,
                PricingCalculationMode.STOREFRONT_PREVIEW,
                pricingLines,
                cart.customerId(),
                null,
                null,
                PricingDiscountInput.none(),
                asOf);
        if (cart.appliedCouponCode() != null) {
            try {
                CouponEvaluationResult eval = couponEvaluator.evaluate(new CouponEvaluationCommand(
                        tenantId, cart.appliedCouponCode(), cart.customerId(), previewCmd, asOf, null));
                return new PricingEvaluationOutcome(
                        eval.pricingResult(),
                        new CartCouponEvaluationSummary(
                                eval.normalizedCode(),
                                true,
                                eval.discountType(),
                                eval.eligibleBasis(),
                                eval.discountAmount(),
                                null));
            } catch (CommerceOsException ex) {
                warnings.add(new CartWarningView("", null, null, "COUPON_INELIGIBLE", 0, 0, ex.getMessage()));
                CartCouponEvaluationSummary failedCoupon = new CartCouponEvaluationSummary(
                        cart.appliedCouponCode(), false, null, Money.zeroInr(), Money.zeroInr(), ex.getMessage());
                return new PricingEvaluationOutcome(pricingCalculator.calculate(previewCmd), failedCoupon);
            }
        }
        return new PricingEvaluationOutcome(pricingCalculator.calculate(previewCmd), null);
    }

    private static Map<String, PricingLineResult> indexLinesById(PricingResult pricingResult) {
        Map<String, PricingLineResult> byId = new LinkedHashMap<>();
        if (pricingResult != null) {
            for (PricingLineResult pl : pricingResult.lines()) {
                byId.put(pl.lineId(), pl);
            }
        }
        return byId;
    }

    private static List<CartItemResponse> buildLineResponses(
            List<CartItem> items,
            ResolvedCartData resolved,
            Map<String, PricingLineResult> pricedByLineId,
            Map<UUID, Integer> aggregateDemand,
            List<CartWarningView> warnings) {
        List<CartItemResponse> responses = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            CartItem item = items.get(i);
            ResolvedVariantConfigurationLine catLine = resolved.catalogLines().get(i);
            PricingLineResult pl = pricedByLineId.get(item.id().toString());
            AvailabilityOutcome avail =
                    computeLineAvailability(item, catLine, resolved.inventoryByVariant(), aggregateDemand);
            if (catLine.valid() && !avail.available()) {
                warnings.add(new CartWarningView(
                        item.id().toString(),
                        catLine.product().id(),
                        item.variantId(),
                        avail.reasonCode(),
                        item.quantity(),
                        avail.maxAvailableQty(),
                        "Requested quantity (" + item.quantity() + ") exceeds available stock ("
                                + avail.maxAvailableQty() + ")."));
            }
            responses.add(toItemResponse(item, catLine, pl, avail));
        }
        return responses;
    }

    private String resolveGstRegistrationName(UUID tenantId, PricingResult pricingResult) {
        if (pricingResult != null) {
            return pricingResult.gstRegistrationType().name();
        }
        return tenantDirectory
                .findTaxSettings(tenantId)
                .map(TenantTaxSettings::gstRegistrationType)
                .map(Enum::name)
                .orElse("UNREGISTERED");
    }

    private record AvailabilityOutcome(boolean available, int maxAvailableQty, String reasonCode) {}

    private static AvailabilityOutcome computeLineAvailability(
            CartItem item,
            ResolvedVariantConfigurationLine catLine,
            Map<UUID, InventorySnapshot> inventoryByVariant,
            Map<UUID, Integer> aggregateDemand) {
        if (!catLine.valid()) {
            return new AvailabilityOutcome(false, 0, catLine.reasonCode());
        }
        Map<UUID, Integer> perUnit = buildPerUnitDemandMap(item, catLine);
        int lineMax = Integer.MAX_VALUE;
        boolean baseShort = false;
        boolean compShort = false;
        for (Map.Entry<UUID, Integer> entry : perUnit.entrySet()) {
            InventorySnapshot snap = inventoryByVariant.get(entry.getKey());
            int avail = snap == null ? 0 : Math.max(0, snap.available());
            lineMax = Math.min(lineMax, avail / entry.getValue());
            if (aggregateDemand.getOrDefault(entry.getKey(), 0) > avail) {
                boolean isBase = entry.getKey().equals(item.variantId());
                baseShort = baseShort || isBase;
                compShort = compShort || !isBase;
            }
        }
        int cappedMax = lineMax == Integer.MAX_VALUE ? 0 : lineMax;
        String code = resolveShortageCode(baseShort, compShort);
        return new AvailabilityOutcome(code == null && cappedMax >= item.quantity(), cappedMax, code);
    }

    private static Map<UUID, Integer> buildPerUnitDemandMap(CartItem item, ResolvedVariantConfigurationLine catLine) {
        Map<UUID, Integer> perUnit = new LinkedHashMap<>();
        perUnit.put(item.variantId(), 1);
        for (ComponentRequirement req : catLine.configuration().componentRequirements()) {
            perUnit.merge(req.componentVariantId(), req.quantity(), Math::addExact);
        }
        return perUnit;
    }

    private static String resolveShortageCode(boolean baseShort, boolean compShort) {
        if (baseShort) {
            return "INSUFFICIENT_STOCK";
        }
        return compShort ? "COMPONENT_STOCK_UNAVAILABLE" : null;
    }

    private static CartItemResponse toItemResponse(
            CartItem item, ResolvedVariantConfigurationLine catLine, PricingLineResult pl, AvailabilityOutcome avail) {
        String title = catLine.product() != null ? catLine.product().title() : "Unavailable Product";
        String slug = catLine.product() != null ? catLine.product().slug() : "";
        String sku = catLine.variant() != null ? catLine.variant().sku() : "";
        String optSig = catLine.variant() != null ? catLine.variant().optionSignature() : "";
        List<CartSelectionView> selections = buildSelectionViews(item, catLine);

        Money zero = Money.zeroInr();
        if (pl != null) {
            return new CartItemResponse(
                    item.id(),
                    item.productId(),
                    title,
                    slug,
                    item.variantId(),
                    sku,
                    optSig,
                    item.quantity(),
                    item.configurationHash(),
                    selections,
                    pl.baseUnitPrice(),
                    pl.addonUnitTotal(),
                    pl.configuredUnitPrice(),
                    pl.extendedLineAmount(),
                    pl.totalDiscountAmount(),
                    pl.taxBreakdown().totalTax(),
                    pl.finalLinePayable(),
                    avail.available(),
                    avail.maxAvailableQty(),
                    item.version());
        }
        return new CartItemResponse(
                item.id(),
                item.productId(),
                title,
                slug,
                item.variantId(),
                sku,
                optSig,
                item.quantity(),
                item.configurationHash(),
                selections,
                zero,
                zero,
                zero,
                zero,
                zero,
                zero,
                zero,
                false,
                0,
                item.version());
    }

    private static List<CartSelectionView> buildSelectionViews(
            CartItem item, ResolvedVariantConfigurationLine catLine) {
        if (catLine.valid() && catLine.configuration() != null) {
            return catLine.configuration().selections().stream()
                    .map(s -> new CartSelectionView(
                            s.addonId(),
                            s.code(),
                            s.type(),
                            s.labelSnapshot(),
                            s.normalizedValue(),
                            s.pricePaise(),
                            s.componentVariantId()))
                    .toList();
        }
        return item.configuration().stream()
                .map(s -> new CartSelectionView(
                        s.addonId(),
                        s.code(),
                        s.type(),
                        s.labelSnapshot(),
                        s.normalizedValue(),
                        0L,
                        s.componentVariantId()))
                .toList();
    }
}
