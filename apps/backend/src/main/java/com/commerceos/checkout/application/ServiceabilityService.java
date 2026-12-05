package com.commerceos.checkout.application;

import com.commerceos.checkout.domain.ShippingPostalPolicy;
import com.commerceos.checkout.internal.persistence.ShippingZoneJdbcRepository;
import com.commerceos.inventory.application.InventoryDtos.StockLocationResponse;
import com.commerceos.inventory.application.StockLocationService;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Merchant-configured serviceability, not a courier availability guarantee. */
@Service
public class ServiceabilityService {
    private final ShippingZoneJdbcRepository zones;
    private final StockLocationService locations;
    private final TenantTransactionExecutor tx;
    private final PublicRateLimiter limiter;

    public ServiceabilityService(
            ShippingZoneJdbcRepository zones,
            StockLocationService locations,
            TenantTransactionExecutor tx,
            PublicRateLimiter limiter) {
        this.zones = zones;
        this.locations = locations;
        this.tx = tx;
        this.limiter = limiter;
    }

    public record ServiceabilityResponse(String postalCode, boolean serviceable, boolean codAvailable) {}

    public ServiceabilityResponse check(String postalCode, HttpServletRequest request) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        limiter.checkTenantIpLimit(
                "storefront-serviceability", tenantId, request, 60, Duration.ofMinutes(1), OutagePolicy.FAIL_CLOSED);
        try {
            ShippingPostalPolicy.validate(Set.of(postalCode));
        } catch (RuntimeException ex) {
            throw CommerceOsException.validationFailed("Invalid destination postal code.", List.of());
        }
        return tx.executeInTenantReadOnlyTransaction(tenantId, () -> {
            StockLocationResponse origin = locations
                    .findActiveLocationSnapshot(tenantId)
                    .orElseThrow(() -> CommerceOsException.conflict("Active stock origin is not configured."));
            if (!"IN".equals(origin.countryCode())
                    || origin.stateCode().isBlank()
                    || origin.addressLine1().isBlank()
                    || origin.city().isBlank()) {
                throw CommerceOsException.conflict("Active stock origin is invalid.");
            }
            try {
                ShippingPostalPolicy.validate(Set.of(origin.postalCode()));
            } catch (RuntimeException ex) {
                throw CommerceOsException.conflict("Active stock origin is invalid.");
            }
            if (!zones.hasActiveZones(tenantId)) {
                throw CommerceOsException.conflict("Shipping zones are not configured.");
            }
            var matches = zones.findActiveByPin(tenantId, postalCode);
            if (matches.size() > 1) {
                throw CommerceOsException.conflict("Shipping configuration is ambiguous.");
            }
            if (matches.isEmpty()) {
                return new ServiceabilityResponse(postalCode, false, false);
            }
            var enabled = matches.getFirst().codRules().get("enabled");
            return new ServiceabilityResponse(
                    postalCode, true, enabled != null && enabled.isBoolean() && enabled.asBoolean());
        });
    }
}
