package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.checkout.application.CheckoutContextService.CheckoutContext;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationCommand;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationResult;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingDiscountInput;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.PricingMoneyArithmetic;
import com.commerceos.checkout.domain.ShippingRatePolicy;
import com.commerceos.customers.application.CustomerReadFacade.AddressSnapshotData;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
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

    public CheckoutShippingCalculationService(
            TenantTransactionExecutor transactions,
            CheckoutContextService contexts,
            CheckoutWeightCalculator weights,
            PricingCalculator pricing,
            CouponEvaluator coupons,
            TenantDirectory tenants,
            CatalogReadFacade catalog) {
        this.transactions = Objects.requireNonNull(transactions);
        this.contexts = Objects.requireNonNull(contexts);
        this.weights = Objects.requireNonNull(weights);
        this.pricing = Objects.requireNonNull(pricing);
        this.coupons = Objects.requireNonNull(coupons);
        this.tenants = Objects.requireNonNull(tenants);
        this.catalog = Objects.requireNonNull(catalog);
    }

    public enum PaymentMethod {
        PREPAID,
        COD
    }

    /** This intermediate result does not include ancillary GST. */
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
            long codFeePaise) {}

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
            boolean codEligible = isCodEligible(tenantId, context, codBasis);
            if (paymentMethod == PaymentMethod.COD && !codEligible) {
                throw CommerceOsException.conflict("COD is not available for this checkout.");
            }
            long codFee = paymentMethod == PaymentMethod.COD ? rules.codFeePaise() : 0;
            PricingMoneyArithmetic.checkedAdd(codBasis, codFee, "/checkoutAmount");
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
                    codFee);
        });
    }

    private boolean isCodEligible(UUID tenantId, CheckoutContext context, long codBasis) {
        var rules = context.shippingRules();
        return tenants.isCodEnabled(tenantId)
                && rules.codEnabled()
                && (rules.codMinimumPaise() == null || codBasis >= rules.codMinimumPaise())
                && (rules.codMaximumPaise() == null || codBasis <= rules.codMaximumPaise())
                && (rules.allowCustomItems()
                        || context.cart().lines().stream()
                                .allMatch(line -> line.storedConfiguration().isEmpty()))
                && context.cart().lines().stream()
                        .allMatch(line -> catalog.findProductSnapshot(tenantId, line.productId())
                                .map(product -> product.codAllowed())
                                .orElse(false));
    }
}
