package com.commerceos.customers.application;

import com.commerceos.customers.domain.CustomerAddressRecord;
import com.commerceos.customers.domain.CustomerInputPolicy;
import com.commerceos.customers.domain.CustomerRecord;
import com.commerceos.customers.domain.GuestOrderLinkingPolicy;
import com.commerceos.customers.domain.GuestOrderLinkingPolicy.LinkingEvaluation;
import com.commerceos.customers.internal.persistence.CustomerAddressJdbcRepository;
import com.commerceos.customers.internal.persistence.CustomerJdbcRepository;
import com.commerceos.identity.application.ShopperIdentityPort;
import com.commerceos.identity.application.ShopperIdentityPort.ShopperIdentityView;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Narrow public facade exported by {@code customers} for downstream commerce modules
 * ({@code checkout}, {@code orders}, {@code platformops}) without leaking repositories.
 */
@Service
public class CustomerReadFacade {

    private final CustomerJdbcRepository customerRepository;
    private final CustomerAddressJdbcRepository addressRepository;
    private final ShopperIdentityPort shopperIdentityPort;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CustomerReadFacade(
            CustomerJdbcRepository customerRepository,
            CustomerAddressJdbcRepository addressRepository,
            ShopperIdentityPort shopperIdentityPort,
            TenantTransactionExecutor tenantTxExecutor) {
        this.customerRepository = Objects.requireNonNull(customerRepository, "customerRepository must not be null");
        this.addressRepository = Objects.requireNonNull(addressRepository, "addressRepository must not be null");
        this.shopperIdentityPort = Objects.requireNonNull(shopperIdentityPort, "shopperIdentityPort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record CustomerCheckoutSummary(
            UUID customerId,
            UUID tenantId,
            UUID shopperIdentityId,
            String normalizedEmail,
            String displayName,
            String phone,
            boolean emailVerified,
            boolean active) {}

    public record AddressSnapshotData(
            UUID addressId,
            UUID customerId,
            Long addressVersion,
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country) {

        public AddressSnapshotData(
                UUID addressId,
                UUID customerId,
                String recipientName,
                String phone,
                String line1,
                String line2,
                String city,
                String stateCode,
                String postalCode,
                String country) {
            this(addressId, customerId, null, recipientName, phone, line1, line2, city, stateCode, postalCode, country);
        }
    }

    /** Validates an unregistered guest address using the same policy as saved addresses. */
    public AddressSnapshotData validateGuestAddress(AddressSnapshotData raw) {
        if (raw == null || raw.addressId() != null || raw.customerId() != null || raw.addressVersion() != null) {
            throw CommerceOsException.validationFailed("Invalid guest address.", java.util.List.of());
        }
        java.util.List<FieldViolation> errors = new ArrayList<>();
        String name = CustomerInputPolicy.normalizeRecipientName(raw.recipientName(), "/recipientName", errors);
        String phone = CustomerInputPolicy.normalizePhone(raw.phone(), "/phone", true, errors);
        String line1 = CustomerInputPolicy.normalizeAddressLine(raw.line1(), "/line1", "Address line 1", true, errors);
        String line2 = CustomerInputPolicy.normalizeAddressLine(raw.line2(), "/line2", "Address line 2", false, errors);
        String city = CustomerInputPolicy.normalizeCity(raw.city(), "/city", errors);
        String state = CustomerInputPolicy.normalizeStateCode(raw.stateCode(), "/stateCode", errors);
        String postal = CustomerInputPolicy.normalizePostalCode(raw.postalCode(), "/postalCode", errors);
        String country = CustomerInputPolicy.normalizeCountryCode(raw.country(), "/country", errors);
        if (!errors.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid guest address.", errors);
        }
        return new AddressSnapshotData(null, null, null, name, phone, line1, line2, city, state, postal, country);
    }

    public record ContactSnapshotData(String recipientName, String normalizedEmail, String phone) {}

    /** Normalizes order contact email and phone inputs using platform customer input policies. */
    public ContactSnapshotData validateOrderContact(
            String rawEmail, String rawPhone, String fallbackRecipientName, String fallbackPhone) {
        java.util.List<FieldViolation> errors = new ArrayList<>();
        String normalizedEmail = CustomerInputPolicy.normalizeEmailOrNull(rawEmail, "/contactEmail", errors);
        String phoneInput = (rawPhone == null || rawPhone.isBlank()) ? fallbackPhone : rawPhone;
        String normalizedPhone = CustomerInputPolicy.normalizePhone(phoneInput, "/contactPhone", true, errors);
        String recipientName =
                CustomerInputPolicy.normalizeRecipientName(fallbackRecipientName, "/recipientName", errors);
        if (!errors.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid checkout contact details.", errors);
        }
        return new ContactSnapshotData(recipientName, normalizedEmail, normalizedPhone);
    }

    public record GuestOrderLinkDecision(
            boolean eligible,
            GuestOrderLinkingPolicy.RejectionReason reason,
            UUID customerId,
            String verifiedNormalizedEmail) {}

    public Optional<CustomerCheckoutSummary> findActiveCustomerForShopper(UUID tenantId, UUID shopperIdentityId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (shopperIdentityId == null) {
            return Optional.empty();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Optional<CustomerRecord> customerOpt =
                    customerRepository.findByShopperIdentityId(tenantId, shopperIdentityId);
            if (customerOpt.isEmpty() || !customerOpt.get().isActive()) {
                return Optional.empty();
            }
            CustomerRecord customer = customerOpt.get();
            Optional<ShopperIdentityView> identityOpt =
                    shopperIdentityPort.findShopperById(tenantId, shopperIdentityId);
            boolean verified = identityOpt.isPresent()
                    && identityOpt.get().active()
                    && identityOpt.get().emailVerified();
            return Optional.of(toSummary(customer, verified));
        });
    }

    public boolean isActiveShopper(UUID tenantId, UUID shopperIdentityId) {
        return shopperIdentityId != null
                && shopperIdentityPort
                        .findShopperById(tenantId, shopperIdentityId)
                        .map(ShopperIdentityView::active)
                        .orElse(false);
    }

    public Optional<CustomerCheckoutSummary> findCustomerById(UUID tenantId, UUID customerId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (customerId == null) {
            return Optional.empty();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Optional<CustomerRecord> customerOpt = customerRepository.findById(tenantId, customerId);
            if (customerOpt.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(toVerifiedSummary(tenantId, customerOpt.get()));
        });
    }

    /**
     * Acquires a PostgreSQL {@code FOR SHARE} row lock on {@code customers} inside the active
     * transaction so concurrent DPDP anonymization cannot finalize while a verified-customer
     * promotion reservation is being created.
     */
    public Optional<CustomerCheckoutSummary> findCustomerLockedForShare(UUID tenantId, UUID customerId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (customerId == null) {
            return Optional.empty();
        }
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Optional<CustomerRecord> customerOpt = customerRepository.lockByIdForShare(tenantId, customerId);
            if (customerOpt.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(toVerifiedSummary(tenantId, customerOpt.get()));
        });
    }

    /**
     * Acquires a PostgreSQL {@code FOR SHARE} row lock on {@code customers} by {@code
     * shopperIdentityId} inside the active transaction so cart writes/merges serialize safely
     * against concurrent DPDP customer anonymization.
     */
    public Optional<CustomerCheckoutSummary> findActiveCustomerLockedForShareByShopperId(
            UUID tenantId, UUID shopperIdentityId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (shopperIdentityId == null) {
            return Optional.empty();
        }
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Optional<CustomerRecord> customerOpt =
                    customerRepository.lockByShopperIdentityIdForShare(tenantId, shopperIdentityId);
            if (customerOpt.isEmpty() || !customerOpt.get().isActive()) {
                return Optional.empty();
            }
            return Optional.of(toVerifiedSummary(tenantId, customerOpt.get()));
        });
    }

    private CustomerCheckoutSummary toVerifiedSummary(UUID tenantId, CustomerRecord customer) {
        boolean verified = customer.shopperIdentityId() != null
                && shopperIdentityPort
                        .findShopperById(tenantId, customer.shopperIdentityId())
                        .map(v -> v.active() && v.emailVerified())
                        .orElse(false);
        return toSummary(customer, verified);
    }

    public Optional<AddressSnapshotData> findOwnedAddressSnapshot(UUID tenantId, UUID customerId, UUID addressId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (customerId == null || addressId == null) {
            return Optional.empty();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Optional<CustomerRecord> customerOpt = customerRepository.findById(tenantId, customerId);
            if (customerOpt.isEmpty() || !customerOpt.get().isActive()) {
                return Optional.empty();
            }
            return addressRepository
                    .findByIdAndCustomer(tenantId, customerId, addressId)
                    .map(CustomerReadFacade::toAddressSnapshot);
        });
    }

    /**
     * Evaluates verified guest-order linking eligibility for a registered storefront shopper
     * before Phase 6A performs the actual {@code orders.customer_id} linkage mutation.
     */
    public GuestOrderLinkDecision evaluateGuestOrderLinking(
            UUID tenantId,
            UUID shopperIdentityId,
            String guestOrderEmail,
            UUID existingOrderCustomerId,
            boolean historicalOrderExcluded) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (shopperIdentityId == null) {
            return new GuestOrderLinkDecision(
                    false, GuestOrderLinkingPolicy.RejectionReason.CUSTOMER_NOT_ELIGIBLE, null, null);
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            CustomerRecord customer = customerRepository
                    .findByShopperIdentityId(tenantId, shopperIdentityId)
                    .orElse(null);
            ShopperIdentityView identity = shopperIdentityPort
                    .findShopperById(tenantId, shopperIdentityId)
                    .orElse(null);
            LinkingEvaluation eval = GuestOrderLinkingPolicy.evaluate(
                    tenantId,
                    customer,
                    identity != null ? identity.tenantId() : null,
                    identity != null ? identity.normalizedEmail() : null,
                    identity != null && identity.emailVerified(),
                    identity != null && identity.active(),
                    guestOrderEmail,
                    existingOrderCustomerId,
                    historicalOrderExcluded);
            return new GuestOrderLinkDecision(
                    eval.eligible(),
                    eval.reason(),
                    eval.eligible() && customer != null ? customer.id() : null,
                    eval.eligible() && identity != null ? identity.normalizedEmail() : null);
        });
    }

    private static CustomerCheckoutSummary toSummary(CustomerRecord customer, boolean emailVerified) {
        return new CustomerCheckoutSummary(
                customer.id(),
                customer.tenantId(),
                customer.shopperIdentityId(),
                customer.normalizedEmail(),
                customer.displayName(),
                customer.phone(),
                emailVerified,
                customer.isActive());
    }

    private static AddressSnapshotData toAddressSnapshot(CustomerAddressRecord address) {
        return new AddressSnapshotData(
                address.id(),
                address.customerId(),
                address.version(),
                address.recipientName(),
                address.phone(),
                address.line1(),
                address.line2(),
                address.city(),
                address.stateCode(),
                address.postalCode(),
                address.country());
    }
}
