package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.ProductSnapshot;
import com.commerceos.catalog.application.CatalogReadFacade.VariantSnapshot;
import com.commerceos.checkout.application.CheckoutContextService.CheckoutContext;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationCommand;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationResult;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingDiscountInput;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.domain.CodEligibilityPolicy;
import com.commerceos.checkout.domain.CodEligibilityPolicy.CodEligibilityDecision;
import com.commerceos.checkout.domain.CodEligibilityPolicy.CodLineInput;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.PricingMoneyArithmetic;
import com.commerceos.checkout.domain.ShippingRatePolicy;
import com.commerceos.checkout.domain.ShippingRatePolicy.Method;
import com.commerceos.checkout.domain.ShippingRatePolicy.WeightSlab;
import com.commerceos.customers.application.CustomerReadFacade.AddressSnapshotData;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Internal merchandise and shipping calculation sharing the trusted checkout snapshot. */
@Service
public class CheckoutShippingCalculationService {
    private final TenantTransactionExecutor transactions;
    private final CheckoutContextService contexts;
    private final CheckoutWeightCalculator weights;
    private final PricingCalculator pricing;
    private final CouponEvaluator coupons;
    private final TenantDirectory tenants;
    private final CatalogReadFacade catalog;
    private final CheckoutAncillaryTaxService ancillaryTaxes;

    public CheckoutShippingCalculationService(
            TenantTransactionExecutor transactions,
            CheckoutContextService contexts,
            CheckoutWeightCalculator weights,
            PricingCalculator pricing,
            CouponEvaluator coupons,
            TenantDirectory tenants,
            CatalogReadFacade catalog,
            CheckoutAncillaryTaxService ancillaryTaxes) {
        this.transactions = Objects.requireNonNull(transactions);
        this.contexts = Objects.requireNonNull(contexts);
        this.weights = Objects.requireNonNull(weights);
        this.pricing = Objects.requireNonNull(pricing);
        this.coupons = Objects.requireNonNull(coupons);
        this.tenants = Objects.requireNonNull(tenants);
        this.catalog = Objects.requireNonNull(catalog);
        this.ancillaryTaxes = Objects.requireNonNull(ancillaryTaxes);
    }

    public enum PaymentMethod {
        PREPAID,
        COD
    }

    public record TaxTotals(
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long totalGstPaise,
            long payablePaise) {}

    public record LineCatalogDetail(String productSlug, String optionSignature, boolean codAllowed) {}

    /** Immutable calculation, including authoritative merchandise and ancillary tax snapshots. */
    public record ShippingCalculation(
            CheckoutContext context,
            int weightGrams,
            PricingResult merchandise,
            CouponEvaluationResult coupon,
            long shippingBeforeDiscountPaise,
            long shippingDiscountPaise,
            long shippingAfterDiscountPaise,
            PaymentMethod paymentMethod,
            boolean codEligible,
            long codFeePaise,
            CheckoutAncillaryTaxService.ChargeTax shippingTax,
            CheckoutAncillaryTaxService.ChargeTax codTax,
            TaxTotals totals,
            boolean storeCodEnabled,
            boolean thresholdReached,
            WeightSlab selectedSlab,
            Map<String, LineCatalogDetail> lineCatalogDetails) {

        public ShippingCalculation {
            lineCatalogDetails = lineCatalogDetails == null ? Map.of() : Map.copyOf(lineCatalogDetails);
        }

        public ShippingCalculation(
                CheckoutContext context,
                int weightGrams,
                PricingResult merchandise,
                CouponEvaluationResult coupon,
                long shippingBeforeDiscountPaise,
                long shippingDiscountPaise,
                long shippingAfterDiscountPaise,
                PaymentMethod paymentMethod,
                boolean codEligible,
                long codFeePaise,
                CheckoutAncillaryTaxService.ChargeTax shippingTax,
                CheckoutAncillaryTaxService.ChargeTax codTax,
                TaxTotals totals) {
            this(
                    context,
                    weightGrams,
                    merchandise,
                    coupon,
                    shippingBeforeDiscountPaise,
                    shippingDiscountPaise,
                    shippingAfterDiscountPaise,
                    paymentMethod,
                    codEligible,
                    codFeePaise,
                    shippingTax,
                    codTax,
                    totals,
                    false,
                    false,
                    null,
                    Map.of());
        }
    }

    public ShippingCalculation calculate(
            UUID tenantId,
            UUID shopperId,
            String guestToken,
            long cartVersion,
            UUID addressId,
            AddressSnapshotData guestAddress) {
        return calculate(tenantId, shopperId, guestToken, cartVersion, addressId, guestAddress, PaymentMethod.PREPAID);
    }

    public ShippingCalculation calculate(
            UUID tenantId,
            UUID shopperId,
            String guestToken,
            long cartVersion,
            UUID addressId,
            AddressSnapshotData guestAddress,
            PaymentMethod paymentMethod) {
        Objects.requireNonNull(paymentMethod, "paymentMethod must not be null");
        return transactions.executeInTenantWriteRepeatableReadTransaction(tenantId, () -> {
            CheckoutContext context =
                    contexts.resolve(tenantId, shopperId, guestToken, cartVersion, addressId, guestAddress);
            int weight = weights.calculate(context);
            var lines = context.cart().lines().stream()
                    .map(line -> new PricingLineCommand(
                            line.itemId().toString(),
                            line.productId(),
                            line.variantId(),
                            line.quantity(),
                            line.selectionInputs()))
                    .toList();
            var command = new PricingCommand(
                    tenantId,
                    PricingCalculationMode.CHECKOUT,
                    lines,
                    context.cart().customerId(),
                    null,
                    context.destination().stateCode(),
                    PricingDiscountInput.none(),
                    null);
            CouponEvaluationResult coupon = context.cart().appliedCouponCode() == null
                    ? null
                    : coupons.evaluate(new CouponEvaluationCommand(
                            tenantId,
                            context.cart().appliedCouponCode(),
                            context.cart().customerId(),
                            command,
                            null,
                            null));
            PricingResult merchandise = coupon == null ? pricing.calculate(command) : coupon.pricingResult();
            var rules = context.shippingRules();
            long charge = ShippingRatePolicy.calculate(rules.method(), rules.flatChargePaise(), rules.slabs(), weight);
            WeightSlab selectedSlab = selectSlab(rules.method(), rules.slabs(), weight);
            long basis = PricingMoneyArithmetic.checkedSubtract(
                    merchandise.configuredMerchandiseSubtotal().amountMinor(),
                    merchandise.totalDiscount().amountMinor(),
                    "/shippingThresholdBasis");
            boolean thresholdReached =
                    rules.freeShippingThresholdPaise() != null && basis >= rules.freeShippingThresholdPaise();
            boolean freeCoupon = coupon != null && coupon.discountType() == CouponDiscountType.FREE_SHIPPING;
            long discount = ShippingRatePolicy.applyShippingDiscount(charge, thresholdReached, freeCoupon);
            long netShipping = PricingMoneyArithmetic.checkedSubtract(charge, discount, "/shipping");
            long codBasis = PricingMoneyArithmetic.checkedAdd(
                    merchandise.finalPayableAmount().amountMinor(), netShipping, "/codOrderValue");
            Map<String, LineCatalogDetail> lineCatalogDetails = resolveLineCatalogDetails(tenantId, context);
            boolean storeCodEnabled = tenants.isCodEnabled(tenantId);
            CodEligibilityDecision codDecision =
                    evaluateCodEligibility(storeCodEnabled, context, codBasis, lineCatalogDetails);
            boolean codEligible = codDecision.eligible();
            if (paymentMethod == PaymentMethod.COD && !codEligible) {
                throw CommerceOsException.conflict(codDecision.safeReason());
            }
            long codFee = paymentMethod == PaymentMethod.COD ? rules.codFeePaise() : 0;
            var shippingTax = ancillaryTaxes.calculate(merchandise, netShipping, rules.shippingTaxRuleId());
            var codTax = ancillaryTaxes.calculate(merchandise, codFee, rules.codTaxRuleId());
            var totals = calculateTotals(merchandise, shippingTax, codTax);
            return new ShippingCalculation(
                    context,
                    weight,
                    merchandise,
                    coupon,
                    charge,
                    discount,
                    netShipping,
                    paymentMethod,
                    codEligible,
                    codFee,
                    shippingTax,
                    codTax,
                    totals,
                    storeCodEnabled,
                    thresholdReached,
                    selectedSlab,
                    lineCatalogDetails);
        });
    }

    private static TaxTotals calculateTotals(
            PricingResult merchandise,
            CheckoutAncillaryTaxService.ChargeTax shipping,
            CheckoutAncillaryTaxService.ChargeTax cod) {
        var ship = shipping.calculation();
        var cash = cod.calculation();
        long taxable = sum(
                merchandise.totalTaxableAmount().amountMinor(),
                ship.taxableAmount().amountMinor(),
                cash.taxableAmount().amountMinor());
        long cgst = sum(
                merchandise.totalCgst().amountMinor(),
                ship.taxBreakdown().cgst().amountMinor(),
                cash.taxBreakdown().cgst().amountMinor());
        long sgst = sum(
                merchandise.totalSgst().amountMinor(),
                ship.taxBreakdown().sgst().amountMinor(),
                cash.taxBreakdown().sgst().amountMinor());
        long utgst = sum(
                merchandise.totalUtgst().amountMinor(),
                ship.taxBreakdown().utgst().amountMinor(),
                cash.taxBreakdown().utgst().amountMinor());
        long igst = sum(
                merchandise.totalIgst().amountMinor(),
                ship.taxBreakdown().igst().amountMinor(),
                cash.taxBreakdown().igst().amountMinor());
        long totalGst = sum(
                merchandise.totalGst().amountMinor(),
                ship.taxBreakdown().totalTax().amountMinor(),
                cash.taxBreakdown().totalTax().amountMinor());
        long payable = sum(
                merchandise.finalPayableAmount().amountMinor(),
                ship.finalPayable().amountMinor(),
                cash.finalPayable().amountMinor());
        if (sum(cgst, sgst, sum(utgst, igst, 0)) != totalGst || sum(taxable, totalGst, 0) != payable) {
            throw new IllegalStateException("Checkout tax totals failed reconciliation.");
        }
        return new TaxTotals(taxable, cgst, sgst, utgst, igst, totalGst, payable);
    }

    private static long sum(long first, long second, long third) {
        return PricingMoneyArithmetic.checkedAdd(
                PricingMoneyArithmetic.checkedAdd(first, second, "/checkoutTotal"), third, "/checkoutTotal");
    }

    private static WeightSlab selectSlab(Method method, java.util.List<WeightSlab> slabs, int weightGrams) {
        if (method != Method.WEIGHT_SLAB) {
            return null;
        }
        return ShippingRatePolicy.validateSlabs(slabs).stream()
                .filter(s -> weightGrams > s.minimumExclusiveGrams() && weightGrams <= s.maximumInclusiveGrams())
                .findFirst()
                .orElse(null);
    }

    private Map<String, LineCatalogDetail> resolveLineCatalogDetails(UUID tenantId, CheckoutContext context) {
        Map<UUID, ProductSnapshot> productsById = new LinkedHashMap<>();
        Map<UUID, VariantSnapshot> variantsById = new LinkedHashMap<>();
        Map<String, LineCatalogDetail> details = new LinkedHashMap<>();
        for (var line : context.cart().lines()) {
            ProductSnapshot product = productsById.computeIfAbsent(
                    line.productId(),
                    pid -> catalog.findProductSnapshot(tenantId, pid).orElse(null));
            VariantSnapshot variant = variantsById.computeIfAbsent(
                    line.variantId(),
                    vid -> catalog.findVariantSnapshot(tenantId, vid).orElse(null));
            details.put(
                    line.itemId().toString(),
                    new LineCatalogDetail(
                            product != null ? product.slug() : null,
                            variant != null ? variant.optionSignature() : null,
                            product != null && product.codAllowed()));
        }
        return details;
    }

    private static CodEligibilityDecision evaluateCodEligibility(
            boolean storeCodEnabled,
            CheckoutContext context,
            long codBasis,
            Map<String, LineCatalogDetail> lineCatalogDetails) {
        var rules = context.shippingRules();
        var codLines = context.cart().lines().stream()
                .map(line -> {
                    LineCatalogDetail detail =
                            lineCatalogDetails.get(line.itemId().toString());
                    boolean productAllowed = detail != null && detail.codAllowed();
                    boolean hasCustom = !line.storedConfiguration().isEmpty();
                    return new CodLineInput(productAllowed, hasCustom);
                })
                .toList();
        return CodEligibilityPolicy.evaluate(
                storeCodEnabled,
                rules.codEnabled(),
                rules.codMinimumPaise(),
                rules.codMaximumPaise(),
                rules.allowCustomItems(),
                codBasis,
                codLines);
    }
}
