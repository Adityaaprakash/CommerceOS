package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogAddonDtos.NormalizedAddonSelection;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidateProductConfigurationCommand;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.ProductSnapshot;
import com.commerceos.catalog.application.CatalogReadFacade.ResolvedPricingCatalogLine;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.PlaceOfSupplyOutcome;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.PricingDomainModels.PurePricingInput;
import com.commerceos.checkout.domain.PricingDomainModels.PureResolvedLineInput;
import com.commerceos.checkout.domain.PricingDomainModels.ResolvedAddonPrice;
import com.commerceos.checkout.domain.PricingDomainModels.TaxRuleSnapshot;
import com.commerceos.checkout.domain.PricingMoneyArithmetic;
import com.commerceos.checkout.domain.PurePricingEngine;
import com.commerceos.checkout.domain.TaxRule;
import com.commerceos.checkout.domain.TaxRuleMatcher;
import com.commerceos.checkout.internal.persistence.TaxRuleJdbcRepository;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.AddressSnapshotData;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.StockLocationSummary;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.IndiaStateCode;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TenantTaxSettings;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Authoritative transactional pricing orchestrator separating trusted data resolution
 * (tenancy, catalog, stock origin, customer address, tax rules) from {@link PurePricingEngine}.
 */
@Service
public class AuthoritativePricingService implements PricingCalculator {

    private final TenantDirectory tenantDirectory;
    private final CatalogReadFacade catalogReadFacade;
    private final InventoryReadFacade inventoryReadFacade;
    private final CustomerReadFacade customerReadFacade;
    private final TaxRuleJdbcRepository taxRuleRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final Clock clock;
    private final MeterRegistry meterRegistry;
    private final EntitlementChecker entitlementChecker;

    public AuthoritativePricingService(
            TenantDirectory tenantDirectory,
            CatalogReadFacade catalogReadFacade,
            InventoryReadFacade inventoryReadFacade,
            CustomerReadFacade customerReadFacade,
            TaxRuleJdbcRepository taxRuleRepository,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this(
                tenantDirectory,
                catalogReadFacade,
                inventoryReadFacade,
                customerReadFacade,
                taxRuleRepository,
                tenantTxExecutor,
                clock,
                meterRegistryProvider,
                null,
                false);
    }

    @Autowired
    public AuthoritativePricingService(
            TenantDirectory tenantDirectory,
            CatalogReadFacade catalogReadFacade,
            InventoryReadFacade inventoryReadFacade,
            CustomerReadFacade customerReadFacade,
            TaxRuleJdbcRepository taxRuleRepository,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider,
            EntitlementChecker entitlementChecker) {
        this(
                tenantDirectory,
                catalogReadFacade,
                inventoryReadFacade,
                customerReadFacade,
                taxRuleRepository,
                tenantTxExecutor,
                clock,
                meterRegistryProvider,
                Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null"),
                true);
    }

    private AuthoritativePricingService(
            TenantDirectory tenantDirectory,
            CatalogReadFacade catalogReadFacade,
            InventoryReadFacade inventoryReadFacade,
            CustomerReadFacade customerReadFacade,
            TaxRuleJdbcRepository taxRuleRepository,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider,
            EntitlementChecker entitlementChecker,
            boolean entitlementEnforced) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.inventoryReadFacade = Objects.requireNonNull(inventoryReadFacade, "inventoryReadFacade must not be null");
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.taxRuleRepository = Objects.requireNonNull(taxRuleRepository, "taxRuleRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        this.entitlementChecker = entitlementChecker;
    }

    @Override
    public PricingResult calculate(PricingCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        Instant asOf = command.effectiveAsOf() != null ? command.effectiveAsOf() : clock.instant();
        validateCommandEnvelope(command);

        try {
            PricingResult result = tenantTxExecutor.executeInTenantRepeatableReadTransaction(
                    tenantId, () -> resolveAndCalculateInTx(command, asOf));
            recordMetric(command.mode(), result.gstRegistrationType(), "success");
            return result;
        } catch (RuntimeException ex) {
            recordMetric(command.mode(), null, "rejected");
            throw ex;
        }
    }

    private PricingResult resolveAndCalculateInTx(PricingCommand command, Instant asOf) {
        UUID tenantId = command.tenantId();
        TenantRecord tenant = tenantDirectory
                .findTenantById(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant workspace was not found."));
        assertTenantEligible(tenant, command.mode());

        TenantTaxSettings taxSettings = tenantDirectory
                .findTaxSettings(tenantId)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.TAX_CONFIGURATION_MISSING, "Tenant tax settings were not found."));

        String originStateCode = inventoryReadFacade
                .findActiveStockLocation(tenantId)
                .map(StockLocationSummary::stateCode)
                .orElse(null);
        String destStateCode = resolveDestinationState(command);
        PlaceOfSupplyOutcome placeOfSupply = PlaceOfSupplyPolicy.determine(
                taxSettings, originStateCode, destStateCode, command.mode() == PricingCalculationMode.CHECKOUT);

        boolean requirePublished = command.mode() != PricingCalculationMode.MERCHANT_PREVIEW;
        List<ValidateProductConfigurationCommand> catalogCmds = command.lines().stream()
                .map(line -> new ValidateProductConfigurationCommand(
                        tenantId, line.productId(), line.variantId(), line.addonSelections(), requirePublished))
                .toList();
        List<ResolvedPricingCatalogLine> resolvedCatalog =
                catalogReadFacade.resolveConfigurationsForPricing(tenantId, catalogCmds);

        List<TaxRule> activeRules = taxSettings.gstRegistrationType() == GstRegistrationType.REGULAR
                ? taxRuleRepository.findActiveEffectiveRules(tenantId, asOf)
                : List.of();

        List<PureResolvedLineInput> pureLines =
                buildPureLines(command.lines(), resolvedCatalog, taxSettings.gstRegistrationType(), activeRules, asOf);

        long orderDiscountPaise = PricingMoneyArithmetic.requireInr(
                        command.discount().orderDiscountAmount(), "/discount/orderDiscountAmount")
                .amountMinor();

        PurePricingInput pureInput = new PurePricingInput(
                tenantId,
                Money.INR,
                command.mode(),
                asOf,
                taxSettings.taxInclusivePricing(),
                taxSettings.gstRegistrationType(),
                taxSettings.version(),
                placeOfSupply,
                pureLines,
                orderDiscountPaise,
                command.discount().discountReference());

        return PurePricingEngine.calculate(pureInput);
    }

    private static void validateCommandEnvelope(PricingCommand command) {
        if (command.lines().isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "At least one pricing line is required.",
                    List.of(new FieldViolation("/lines", "Pricing lines must not be empty.", "EMPTY_LINES")));
        }
        if (command.lines().size() > PurePricingEngine.MAX_LINES_PER_CALCULATION) {
            throw CommerceOsException.validationFailed(
                    "Pricing request exceeds maximum line count.",
                    List.of(new FieldViolation("/lines", "Too many lines.", "MAX_LINES_EXCEEDED")));
        }
        for (int i = 0; i < command.lines().size(); i++) {
            PricingLineCommand line = command.lines().get(i);
            if (line.quantity() < 1 || line.quantity() > PurePricingEngine.MAX_QUANTITY_PER_LINE) {
                throw CommerceOsException.validationFailed(
                        "Line quantity must be between 1 and " + PurePricingEngine.MAX_QUANTITY_PER_LINE + ".",
                        List.of(new FieldViolation(
                                "/lines/" + i + "/quantity", "Invalid quantity.", "INVALID_QUANTITY")));
            }
            PricingMoneyArithmetic.requireInr(line.lineDiscount(), "/lines/" + i + "/lineDiscount");
        }
        PricingMoneyArithmetic.requireInr(command.discount().orderDiscountAmount(), "/discount/orderDiscountAmount");
    }

    private void assertTenantEligible(TenantRecord tenant, PricingCalculationMode mode) {
        if (tenant.status() == TenantStatus.ARCHIVED || tenant.status() == TenantStatus.SUSPENDED) {
            throw CommerceOsException.forbidden("Pricing is unavailable for suspended or archived tenants.");
        }
        if (mode == PricingCalculationMode.CHECKOUT) {
            if (tenant.status() == TenantStatus.RESTRICTED) {
                throw CommerceOsException.forbidden("New checkouts are blocked while tenant workspace is RESTRICTED.");
            }
            if (entitlementChecker != null) {
                entitlementChecker.requireActiveEntitlementAccess(tenant.id());
            }
        }
    }

    private String resolveDestinationState(PricingCommand command) {
        if (command.destinationAddressId() == null) {
            return command.destinationStateCode();
        }
        if (command.customerId() == null) {
            throw CommerceOsException.validationFailed(
                    "customerId is required when destinationAddressId is specified.",
                    List.of(new FieldViolation("/customerId", "Customer ID is required.", "REQUIRED")));
        }
        AddressSnapshotData address = customerReadFacade
                .findOwnedAddressSnapshot(command.tenantId(), command.customerId(), command.destinationAddressId())
                .orElseThrow(() -> CommerceOsException.notFound("Customer delivery address was not found."));
        if (command.destinationStateCode() != null
                && !command.destinationStateCode().isBlank()) {
            String addrGst = IndiaStateCode.resolve(address.stateCode())
                    .map(IndiaStateCode::gstCode)
                    .orElse(address.stateCode());
            String paramGst = IndiaStateCode.resolve(command.destinationStateCode())
                    .map(IndiaStateCode::gstCode)
                    .orElse(command.destinationStateCode());
            if (!addrGst.equals(paramGst)) {
                throw CommerceOsException.validationFailed(
                        "Provided destinationStateCode conflicts with saved customer address.",
                        List.of(new FieldViolation(
                                "/destinationStateCode",
                                "Destination state does not match customer address.",
                                "DESTINATION_STATE_MISMATCH")));
            }
        }
        return address.stateCode();
    }

    private static List<PureResolvedLineInput> buildPureLines(
            List<PricingLineCommand> cmdLines,
            List<ResolvedPricingCatalogLine> catalogLines,
            GstRegistrationType gstMode,
            List<TaxRule> activeRules,
            Instant asOf) {
        List<PureResolvedLineInput> result = new ArrayList<>(cmdLines.size());
        for (int i = 0; i < cmdLines.size(); i++) {
            PricingLineCommand cmd = cmdLines.get(i);
            ResolvedPricingCatalogLine cat = catalogLines.get(i);
            ProductSnapshot product = cat.product();
            var cfg = cat.configuration();

            TaxRuleSnapshot matchedSnapshot = null;
            if (gstMode == GstRegistrationType.REGULAR) {
                TaxRule matched = TaxRuleMatcher.matchRule(
                        activeRules,
                        product.taxClass(),
                        product.hsnCode(),
                        cfg.configuredUnitPrice().amountMinor(),
                        asOf);
                matchedSnapshot = new TaxRuleSnapshot(
                        matched.id(),
                        matched.version(),
                        matched.taxClass(),
                        matched.hsnCode(),
                        matched.gstRateBps(),
                        matched.effectiveFrom(),
                        matched.effectiveTo());
            }

            List<ResolvedAddonPrice> addons = cfg.selections().stream()
                    .map(AuthoritativePricingService::toResolvedAddonPrice)
                    .toList();

            result.add(new PureResolvedLineInput(
                    cmd.lineId(),
                    product.id(),
                    cfg.variantId(),
                    cfg.baseSku(),
                    product.title(),
                    cfg.configurationHash(),
                    cmd.quantity(),
                    cfg.baseUnitPrice(),
                    addons,
                    product.taxClass(),
                    product.hsnCode(),
                    matchedSnapshot,
                    cmd.lineDiscount().amountMinor(),
                    cmd.eligibleForOrderDiscount()));
        }
        return result;
    }

    private static ResolvedAddonPrice toResolvedAddonPrice(NormalizedAddonSelection s) {
        return new ResolvedAddonPrice(
                s.addonId(),
                s.code(),
                s.type(),
                s.labelSnapshot(),
                s.normalizedValue(),
                Money.ofMinor(s.pricePaise(), s.currency()),
                s.componentVariantId(),
                s.componentSku());
    }

    private void recordMetric(PricingCalculationMode mode, GstRegistrationType gstMode, String outcome) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("commerceos.pricing.calculations")
                .tag("mode", mode != null ? mode.name() : "UNKNOWN")
                .tag("gstMode", gstMode != null ? gstMode.name() : "UNRESOLVED")
                .tag("outcome", outcome)
                .register(meterRegistry)
                .increment();
    }
}
