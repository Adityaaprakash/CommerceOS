package com.commerceos.checkout.application;

import com.commerceos.checkout.application.CartReadFacade.CheckoutCartSnapshot;
import com.commerceos.checkout.domain.ShippingRatePolicy.Method;
import com.commerceos.checkout.domain.ShippingRatePolicy.WeightSlab;
import com.commerceos.checkout.internal.persistence.ShippingZoneJdbcRepository;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.AddressSnapshotData;
import com.commerceos.inventory.application.InventoryDtos.StockLocationResponse;
import com.commerceos.inventory.application.StockLocationService;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Internal trusted checkout context; identity and guest token must come from authenticated ingress. */
@Service
public class CheckoutContextService {
    private final TenantTransactionExecutor tx;
    private final CheckoutCartValidator cartValidator;
    private final CustomerReadFacade customers;
    private final StockLocationService locations;
    private final ShippingZoneJdbcRepository zones;
    private final TenantDirectory tenants;

    public CheckoutContextService(
            TenantTransactionExecutor tx,
            CheckoutCartValidator cartValidator,
            CustomerReadFacade customers,
            StockLocationService locations,
            ShippingZoneJdbcRepository zones,
            TenantDirectory tenants) {
        this.tx = Objects.requireNonNull(tx);
        this.cartValidator = Objects.requireNonNull(cartValidator);
        this.customers = Objects.requireNonNull(customers);
        this.locations = Objects.requireNonNull(locations);
        this.zones = Objects.requireNonNull(zones);
        this.tenants = Objects.requireNonNull(tenants);
    }

    public record CheckoutContext(
            CheckoutCartSnapshot cart,
            UUID shopperId,
            AddressSnapshotData destination,
            StockLocationResponse origin,
            UUID shippingZoneId,
            long shippingZoneVersion,
            ShippingRules shippingRules,
            Map<UUID, Integer> inventoryDemand) {
        public CheckoutContext {
            inventoryDemand = Map.copyOf(inventoryDemand);
        }
    }

    /** Immutable data-only snapshot of the zone configuration at the checkout snapshot. */
    public record ShippingRules(
            Method method,
            long flatChargePaise,
            List<WeightSlab> slabs,
            Long freeShippingThresholdPaise,
            boolean codEnabled,
            long codFeePaise,
            Long codMinimumPaise,
            Long codMaximumPaise,
            boolean allowCustomItems,
            UUID shippingTaxRuleId,
            UUID codTaxRuleId) {
        public ShippingRules {
            slabs = List.copyOf(slabs);
        }
    }

    public CheckoutContext resolve(
            UUID tenantId,
            UUID shopperId,
            String guestToken,
            long cartVersion,
            UUID addressId,
            AddressSnapshotData guestAddress) {
        return tx.executeInTenantWriteRepeatableReadTransaction(tenantId, () -> {
            tenants.lockTenantForAuthorization(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));
            if (shopperId != null && !customers.isActiveShopper(tenantId, shopperId)) {
                throw CommerceOsException.notFound("Shopper is unavailable.");
            }
            var lockedCustomer = shopperId == null
                    ? null
                    : customers
                            .findActiveCustomerLockedForShareByShopperId(tenantId, shopperId)
                            .orElseThrow(() -> CommerceOsException.notFound("Customer was not found."));
            StockLocationResponse origin = locations
                    .findActiveLocationSnapshot(tenantId)
                    .orElseThrow(() -> CommerceOsException.conflict("Active stock origin is not configured."));
            CheckoutCartSnapshot cart = cartValidator.validate(tenantId, shopperId, guestToken, cartVersion);
            AddressSnapshotData destination;
            if (cart.guestCart()) {
                if (shopperId != null || addressId != null) {
                    throw CommerceOsException.notFound("Address was not found.");
                }
                destination = customers.validateGuestAddress(guestAddress);
            } else {
                if (shopperId == null || guestAddress != null || cart.customerId() == null) {
                    throw CommerceOsException.notFound("Address was not found.");
                }
                var customer = lockedCustomer;
                if (!customer.customerId().equals(cart.customerId())) {
                    throw CommerceOsException.notFound("Customer was not found.");
                }
                destination = customers
                        .findOwnedAddressSnapshot(tenantId, customer.customerId(), addressId)
                        .orElseThrow(() -> CommerceOsException.notFound("Address was not found."));
            }
            var zone = resolveZone(tenantId, destination.postalCode());
            return new CheckoutContext(
                    cart,
                    shopperId,
                    destination,
                    origin,
                    zone.id(),
                    zone.version(),
                    snapshotRules(zone),
                    CheckoutDemandPolicy.aggregate(cart, cartVersion));
        });
    }

    private com.commerceos.checkout.domain.ShippingZone resolveZone(UUID tenantId, String postalCode) {
        var matches = zones.findActiveByPin(tenantId, postalCode);
        if (matches.size() != 1) {
            throw CommerceOsException.conflict(
                    matches.isEmpty() ? "Destination is not serviceable." : "Shipping configuration is ambiguous.");
        }
        return matches.getFirst();
    }

    private static ShippingRules snapshotRules(com.commerceos.checkout.domain.ShippingZone zone) {
        var rates = zone.rateRules();
        var cod = zone.codRules();
        try {
            ShippingZoneService.validateRates(zone.method(), rates);
            ShippingZoneService.validateCod(cod);
        } catch (RuntimeException ex) {
            throw CommerceOsException.conflict("Shipping configuration is invalid.");
        }
        List<WeightSlab> slabs = new ArrayList<>();
        if (zone.method() == Method.WEIGHT_SLAB) {
            for (var slab : rates.get("slabs")) {
                slabs.add(new WeightSlab(
                        slab.get("minimumExclusiveGrams").asInt(),
                        slab.get("maximumInclusiveGrams").asInt(),
                        slab.get("chargePaise").asLong()));
            }
        }
        return new ShippingRules(
                zone.method(),
                rates.has("flatChargePaise") ? rates.get("flatChargePaise").asLong() : 0,
                slabs,
                optionalAmount(rates, "freeShippingThresholdPaise"),
                cod.has("enabled") && cod.get("enabled").asBoolean(),
                cod.has("feePaise") ? cod.get("feePaise").asLong() : 0,
                optionalAmount(cod, "minimumPaise"),
                optionalAmount(cod, "maximumPaise"),
                cod.has("allowCustomItems") && cod.get("allowCustomItems").asBoolean(),
                optionalRuleId(rates, "shippingTaxRuleId"),
                optionalRuleId(cod, "taxRuleId"));
    }

    private static UUID optionalRuleId(tools.jackson.databind.JsonNode node, String field) {
        return node.has(field) ? UUID.fromString(node.get(field).asString()) : null;
    }

    private static Long optionalAmount(tools.jackson.databind.JsonNode node, String field) {
        return node.has(field) ? node.get(field).asLong() : null;
    }
}
