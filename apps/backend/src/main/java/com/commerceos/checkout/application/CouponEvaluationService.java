package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.checkout.application.CouponEvaluator.CouponConditionsSnapshot;
import com.commerceos.checkout.application.CouponEvaluator.PromotionRuleSnapshot;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingDiscountInput;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.domain.Coupon;
import com.commerceos.checkout.domain.CouponCounter;
import com.commerceos.checkout.domain.CouponInputPolicy;
import com.commerceos.checkout.domain.CouponOperationIdentity;
import com.commerceos.checkout.domain.PricingDomainModels.PricingLineResult;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.PromotionEvaluationPolicy;
import com.commerceos.checkout.domain.PromotionEvaluationPolicy.PurePromotionInput;
import com.commerceos.checkout.domain.PromotionEvaluationPolicy.PurePromotionLine;
import com.commerceos.checkout.domain.PromotionEvaluationPolicy.PurePromotionResult;
import com.commerceos.checkout.domain.PromotionRule;
import com.commerceos.checkout.domain.PurePricingEngine;
import com.commerceos.checkout.internal.persistence.CouponCounterJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponJdbcRepository;
import com.commerceos.checkout.internal.ratelimit.RedisCouponProbeRateLimiter;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.CustomerCheckoutSummary;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Authoritative read-only coupon evaluation service sharing one consistent PostgreSQL
 * {@code REPEATABLE READ} snapshot (or compatible active outer transaction) with {@link PricingCalculator}.
 * Never consumes coupon usage counters or creates inventory holds.
 */
@Service
public class CouponEvaluationService implements CouponEvaluator {

    private final PricingCalculator pricingCalculator;
    private final CouponJdbcRepository couponRepository;
    private final CouponCounterJdbcRepository counterRepository;
    private final CatalogReadFacade catalogReadFacade;
    private final CustomerReadFacade customerReadFacade;
    private final RedisCouponProbeRateLimiter probeRateLimiter;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public CouponEvaluationService(
            PricingCalculator pricingCalculator,
            CouponJdbcRepository couponRepository,
            CouponCounterJdbcRepository counterRepository,
            CatalogReadFacade catalogReadFacade,
            CustomerReadFacade customerReadFacade,
            RedisCouponProbeRateLimiter probeRateLimiter,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.pricingCalculator = Objects.requireNonNull(pricingCalculator, "pricingCalculator must not be null");
        this.couponRepository = Objects.requireNonNull(couponRepository, "couponRepository must not be null");
        this.counterRepository = Objects.requireNonNull(counterRepository, "counterRepository must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.probeRateLimiter = Objects.requireNonNull(probeRateLimiter, "probeRateLimiter must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    @Override
    public CouponEvaluationResult evaluate(CouponEvaluationCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        PricingCommand pricingCmd = Objects.requireNonNull(command.pricingCommand(), "pricingCommand must not be null");
        if (!tenantId.equals(pricingCmd.tenantId())) {
            throw CommerceOsException.validationFailed(
                    "Pricing command tenantId must match evaluation tenantId.",
                    List.of(new FieldViolation("/pricingCommand/tenantId", "Tenant mismatch.", "TENANT_MISMATCH")));
        }

        if (command.probeContext() != null) {
            probeRateLimiter.checkProbeLimit(
                    tenantId,
                    command.probeContext().actorKey(),
                    command.probeContext().httpRequest());
        }

        List<FieldViolation> violations = new ArrayList<>();
        String normalizedCode =
                CouponInputPolicy.normalizeRequiredCode(command.couponCode(), "/couponCode", violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid coupon code format.", violations);
        }

        Instant asOf = command.effectiveAsOf() != null ? command.effectiveAsOf() : clock.instant();
        boolean shopperProbe = command.probeContext() != null;
        try {
            CouponEvaluationResult result = tenantTxExecutor.executeInTenantRepeatableReadTransaction(
                    tenantId, () -> evaluateInSnapshot(command, normalizedCode, asOf, shopperProbe));
            recordEvaluationMetric("success");
            return result;
        } catch (CommerceOsException ex) {
            recordEvaluationMetric("rejected");
            throw ex;
        }
    }

    /**
     * Package-shared helper invoked by {@link CouponReservationService} inside its already-locked
     * transaction after customer/coupon row locks have been acquired.
     */
    PureEvaluationWithPricing evaluateForLockedCoupon(
            UUID tenantId,
            Coupon coupon,
            PricingCommand basePricingCmd,
            UUID customerId,
            CustomerCheckoutSummary customerSummary,
            Instant evaluationTime) {
        PricingResult baseline = pricingCalculator.calculate(stripDiscount(basePricingCmd, evaluationTime));
        List<PromotionRule> rules = couponRepository.findRulesByCouponId(tenantId, coupon.id());
        Map<UUID, Set<UUID>> productCollections = loadProductCollections(tenantId, baseline.lines());
        List<PurePromotionLine> promoLines =
                buildPromoLines(baseline.lines(), basePricingCmd.lines(), productCollections);

        PurePromotionResult promoResult = PromotionEvaluationPolicy.evaluate(new PurePromotionInput(
                coupon,
                rules,
                evaluationTime,
                customerId,
                customerSummary != null && customerSummary.active(),
                customerSummary != null && customerSummary.emailVerified(),
                promoLines));

        PricingResult discountedResult = PurePricingEngine.recalculateWithOrderDiscount(
                baseline,
                promoResult.discountAmountPaise(),
                "COUPON:" + coupon.normalizedCode(),
                Set.copyOf(promoResult.eligibleLineIds()));
        return new PureEvaluationWithPricing(promoResult, discountedResult, rules);
    }

    private CouponEvaluationResult evaluateInSnapshot(
            CouponEvaluationCommand command, String normalizedCode, Instant asOf, boolean shopperProbe) {
        UUID tenantId = command.tenantId();
        Coupon coupon = couponRepository
                .findActiveByNormalizedCode(tenantId, normalizedCode)
                .orElseThrow(() -> invalidCouponException(shopperProbe, "Coupon code is invalid or unavailable."));

        CustomerCheckoutSummary customerSummary = resolveCustomerSummary(tenantId, command.customerId());
        PureEvaluationWithPricing evaluated;
        try {
            evaluated = evaluateForLockedCoupon(
                    tenantId, coupon, command.pricingCommand(), command.customerId(), customerSummary, asOf);
        } catch (CommerceOsException ex) {
            if (shopperProbe && ex.errorCode() == ApiErrorCode.COUPON_INVALID) {
                throw invalidCouponException(true, "Coupon code is invalid or not eligible for this order.");
            }
            throw ex;
        }

        Optional<CouponCounter> globalCounter = counterRepository.findGlobalCounter(tenantId, coupon.id());
        Integer globalRemaining = computeRemaining(coupon.usageCap(), globalCounter.orElse(null));
        if (globalRemaining != null && globalRemaining <= 0) {
            throw shopperProbe
                    ? invalidCouponException(true, "Coupon code is invalid or not eligible for this order.")
                    : CommerceOsException.of(ApiErrorCode.COUPON_CAP_REACHED, "Coupon global usage limit reached.");
        }

        Integer customerRemaining = null;
        if (coupon.perCustomerCap() != null && command.customerId() != null) {
            String custKey = CouponOperationIdentity.verifiedCustomerKey(command.customerId());
            Optional<CouponCounter> custCounter = counterRepository.findCustomerCounter(tenantId, coupon.id(), custKey);
            customerRemaining = computeRemaining(coupon.perCustomerCap(), custCounter.orElse(null));
            if (customerRemaining != null && customerRemaining <= 0) {
                throw shopperProbe
                        ? invalidCouponException(true, "Coupon code is invalid or not eligible for this order.")
                        : CommerceOsException.of(
                                ApiErrorCode.COUPON_CAP_REACHED, "Coupon per-customer usage limit reached.");
            }
        }

        PurePromotionResult promo = evaluated.promoResult();
        List<PromotionRuleSnapshot> ruleSnapshots = evaluated.rules().stream()
                .map(r -> new PromotionRuleSnapshot(r.ruleType(), r.productId(), r.collectionId()))
                .toList();
        CouponConditionsSnapshot conditions = new CouponConditionsSnapshot(
                coupon.discountAmountPaise(),
                coupon.discountRateBps(),
                coupon.maxDiscountPaise(),
                coupon.minSubtotalPaise(),
                coupon.validFrom(),
                coupon.validUntil(),
                coupon.usageCap(),
                coupon.perCustomerCap(),
                coupon.appliesToAll(),
                coupon.verifiedCustomerRequired(),
                ruleSnapshots);
        return new CouponEvaluationResult(
                promo.couponId(),
                promo.normalizedCode(),
                promo.couponVersion(),
                promo.discountType(),
                Money.inr(promo.eligibleBasisPaise()),
                Money.inr(promo.discountAmountPaise()),
                promo.eligibleLineIds(),
                promo.excludedLineIds(),
                globalRemaining,
                customerRemaining,
                evaluated.pricingResult(),
                conditions);
    }

    private CustomerCheckoutSummary resolveCustomerSummary(UUID tenantId, UUID customerId) {
        if (customerId == null) {
            return null;
        }
        return customerReadFacade
                .findCustomerById(tenantId, customerId)
                .orElseThrow(() -> CommerceOsException.notFound("Customer record was not found."));
    }

    private Map<UUID, Set<UUID>> loadProductCollections(UUID tenantId, List<PricingLineResult> lines) {
        List<UUID> productIds =
                lines.stream().map(PricingLineResult::productId).distinct().toList();
        return catalogReadFacade.findPublishedCollectionIdsByProductIds(tenantId, productIds);
    }

    private static List<PurePromotionLine> buildPromoLines(
            List<PricingLineResult> resolvedLines,
            List<PricingLineCommand> commands,
            Map<UUID, Set<UUID>> productCollections) {
        Map<String, PricingLineCommand> cmdByLineId = new java.util.LinkedHashMap<>(commands.size());
        for (PricingLineCommand c : commands) {
            cmdByLineId.put(c.lineId(), c);
        }
        List<PurePromotionLine> promoLines = new ArrayList<>(resolvedLines.size());
        for (PricingLineResult line : resolvedLines) {
            PricingLineCommand cmd = cmdByLineId.get(line.lineId());
            long existingLineDiscount = cmd != null && cmd.lineDiscount() != null
                    ? cmd.lineDiscount().amountMinor()
                    : 0L;
            promoLines.add(new PurePromotionLine(
                    line.lineId(),
                    line.productId(),
                    productCollections.getOrDefault(line.productId(), Set.of()),
                    line.extendedLineAmount().amountMinor(),
                    existingLineDiscount));
        }
        return promoLines;
    }

    private static PricingCommand stripDiscount(PricingCommand cmd, Instant asOf) {
        return new PricingCommand(
                cmd.tenantId(),
                cmd.mode(),
                cmd.lines(),
                cmd.customerId(),
                cmd.destinationAddressId(),
                cmd.destinationStateCode(),
                PricingDiscountInput.none(),
                asOf);
    }

    private static Integer computeRemaining(Integer cap, CouponCounter counter) {
        if (cap == null) {
            return null;
        }
        if (counter == null) {
            return cap;
        }
        return counter.remainingCapacity(cap);
    }

    private static CommerceOsException invalidCouponException(boolean generic, String detail) {
        return CommerceOsException.of(
                ApiErrorCode.COUPON_INVALID,
                generic ? "Coupon code is invalid or not eligible for this order." : detail);
    }

    private void recordEvaluationMetric(String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.checkout.coupon.evaluations", "outcome", outcome)
                    .increment();
        }
    }

    record PureEvaluationWithPricing(
            PurePromotionResult promoResult, PricingResult pricingResult, List<PromotionRule> rules) {
        PureEvaluationWithPricing(PurePromotionResult promoResult, PricingResult pricingResult) {
            this(promoResult, pricingResult, List.of());
        }
    }
}
