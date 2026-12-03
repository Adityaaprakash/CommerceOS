package com.commerceos.customers.application;

import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.customers.application.CustomerDtos.CustomerAddressListResponse;
import com.commerceos.customers.application.CustomerDtos.CustomerAddressResponse;
import com.commerceos.customers.application.CustomerDtos.UpdateCustomerAddressRequest;
import com.commerceos.customers.domain.CustomerAddressRecord;
import com.commerceos.customers.domain.CustomerInputPolicy;
import com.commerceos.customers.domain.CustomerRecord;
import com.commerceos.customers.internal.persistence.CustomerAddressJdbcRepository;
import com.commerceos.customers.internal.persistence.CustomerJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Application service managing customer delivery addresses with strict ownership checks, India
 * address validation, and atomic parent-locked default-address consistency.
 *
 * <p>Global lock order: {@code tenants (FOR SHARE) -> customers (FOR UPDATE) -> customer_addresses}.
 */
@Service
public class CustomerAddressService {

    public static final int MAX_ADDRESSES_PER_CUSTOMER = 20;

    private final CustomerJdbcRepository customerRepository;
    private final CustomerAddressJdbcRepository addressRepository;
    private final CustomerInitializationService initializationService;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public CustomerAddressService(
            CustomerJdbcRepository customerRepository,
            CustomerAddressJdbcRepository addressRepository,
            CustomerInitializationService initializationService,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.customerRepository = Objects.requireNonNull(customerRepository, "customerRepository must not be null");
        this.addressRepository = Objects.requireNonNull(addressRepository, "addressRepository must not be null");
        this.initializationService =
                Objects.requireNonNull(initializationService, "initializationService must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public CustomerAddressListResponse listAddresses(AuthenticatedActor actor, UUID tenantId) {
        CustomerProfileService.requireVerifiedShopperActor(actor, tenantId);
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord customer = initializationService.ensureCustomerInCurrentTx(tenantId, actor.userId());
            if (!customer.isActive()) {
                throw CommerceOsException.forbidden("Customer account is disabled or anonymized.");
            }
            List<CustomerAddressResponse> items = addressRepository.listByCustomer(tenantId, customer.id()).stream()
                    .map(CustomerAddressService::toResponse)
                    .toList();
            return new CustomerAddressListResponse(items);
        });
    }

    public CustomerAddressResponse getAddress(AuthenticatedActor actor, UUID tenantId, UUID addressId) {
        CustomerProfileService.requireVerifiedShopperActor(actor, tenantId);
        Objects.requireNonNull(addressId, "addressId must not be null");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord customer = initializationService.ensureCustomerInCurrentTx(tenantId, actor.userId());
            if (!customer.isActive()) {
                throw CommerceOsException.forbidden("Customer account is disabled or anonymized.");
            }
            CustomerAddressRecord address = addressRepository
                    .findByIdAndCustomer(tenantId, customer.id(), addressId)
                    .orElseThrow(() -> CommerceOsException.notFound("Customer address was not found."));
            return toResponse(address);
        });
    }

    public CustomerAddressResponse createAddress(
            AuthenticatedActor actor, UUID tenantId, CreateCustomerAddressRequest request) {
        CustomerProfileService.requireVerifiedShopperActor(actor, tenantId);
        Objects.requireNonNull(request, "request must not be null");

        ValidatedAddressInput clean = validateCreate(request);
        Instant now = clock.instant();

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord customer = lockEligibleCustomer(tenantId, actor.userId());
            int currentCount = addressRepository.countByCustomer(tenantId, customer.id());
            if (currentCount >= MAX_ADDRESSES_PER_CUSTOMER) {
                throw CommerceOsException.validationFailed(
                        "Maximum saved addresses limit reached.",
                        List.of(new FieldViolation(
                                "/addresses",
                                "At most " + MAX_ADDRESSES_PER_CUSTOMER + " addresses are permitted.",
                                "ADDRESS_LIMIT_EXCEEDED")));
            }

            boolean makeDefault = currentCount == 0 || Boolean.TRUE.equals(request.defaultFlag());
            if (makeDefault && currentCount > 0) {
                addressRepository.clearDefaultForCustomer(tenantId, customer.id(), now);
            }

            CustomerAddressRecord created = new CustomerAddressRecord(
                    UUID.randomUUID(),
                    tenantId,
                    customer.id(),
                    clean.recipientName(),
                    clean.phone(),
                    clean.line1(),
                    clean.line2(),
                    clean.city(),
                    clean.stateCode(),
                    clean.postalCode(),
                    clean.country(),
                    makeDefault,
                    1L,
                    now,
                    now);
            addressRepository.insert(created);

            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    "shopper:" + actor.userId(),
                    ActorType.SHOPPER,
                    null,
                    "CUSTOMER_ADDRESS_CREATED",
                    "customer_address:" + created.id(),
                    AuditResult.SUCCESS,
                    Map.of(
                            "customerId", customer.id().toString(),
                            "stateCode", created.stateCode(),
                            "defaultFlag", created.defaultFlag()),
                    now,
                    MDC.get("traceId")));
            recordMetric("create");
            return toResponse(created);
        });
    }

    public CustomerAddressResponse updateAddress(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID addressId,
            long expectedVersion,
            UpdateCustomerAddressRequest request) {
        CustomerProfileService.requireVerifiedShopperActor(actor, tenantId);
        Objects.requireNonNull(addressId, "addressId must not be null");
        Objects.requireNonNull(request, "request must not be null");

        ValidatedPatchInput patch = validateUpdate(request);
        Instant now = clock.instant();

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord customer = lockEligibleCustomer(tenantId, actor.userId());
            CustomerAddressRecord lockedAddr = addressRepository
                    .lockByIdAndCustomer(tenantId, customer.id(), addressId)
                    .orElseThrow(() -> CommerceOsException.notFound("Customer address was not found."));
            if (lockedAddr.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Address ETag version mismatch; reload and retry.");
            }

            boolean nextDefault = resolveNextDefault(tenantId, customer.id(), request.defaultFlag(), lockedAddr, now);
            ValidatedAddressInput merged = mergePatch(patch, request, lockedAddr);

            int rows = addressRepository.updateWithVersion(
                    tenantId,
                    customer.id(),
                    addressId,
                    merged.recipientName(),
                    merged.phone(),
                    merged.line1(),
                    merged.line2(),
                    merged.city(),
                    merged.stateCode(),
                    merged.postalCode(),
                    merged.country(),
                    nextDefault,
                    expectedVersion,
                    now);
            if (rows != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent customer address modification detected.");
            }

            auditUpdateSuccess(
                    actor.userId(), tenantId, customer.id(), addressId, merged.stateCode(), nextDefault, now);
            recordMetric("update");
            CustomerAddressRecord updated = addressRepository
                    .findByIdAndCustomer(tenantId, customer.id(), addressId)
                    .orElseThrow();
            return toResponse(updated);
        });
    }

    private boolean resolveNextDefault(
            UUID tenantId, UUID customerId, Boolean requestedDefault, CustomerAddressRecord existing, Instant now) {
        boolean nextDefault = requestedDefault != null ? requestedDefault : existing.defaultFlag();
        if (nextDefault && !existing.defaultFlag()) {
            addressRepository.clearDefaultForCustomer(tenantId, customerId, now);
        }
        return nextDefault;
    }

    private static ValidatedAddressInput mergePatch(
            ValidatedPatchInput patch, UpdateCustomerAddressRequest request, CustomerAddressRecord existing) {
        String recipientName = Objects.requireNonNullElse(patch.recipientName(), existing.recipientName());
        String phone = Objects.requireNonNullElse(patch.phone(), existing.phone());
        String line1 = Objects.requireNonNullElse(patch.line1(), existing.line1());
        String line2 = Boolean.TRUE.equals(request.clearLine2())
                ? null
                : (patch.line2() != null ? patch.line2() : existing.line2());
        String city = Objects.requireNonNullElse(patch.city(), existing.city());
        String stateCode = Objects.requireNonNullElse(patch.stateCode(), existing.stateCode());
        String postalCode = Objects.requireNonNullElse(patch.postalCode(), existing.postalCode());
        String country = Objects.requireNonNullElse(patch.country(), existing.country());
        return new ValidatedAddressInput(recipientName, phone, line1, line2, city, stateCode, postalCode, country);
    }

    private void auditUpdateSuccess(
            UUID shopperIdentityId,
            UUID tenantId,
            UUID customerId,
            UUID addressId,
            String stateCode,
            boolean defaultFlag,
            Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "shopper:" + shopperIdentityId,
                ActorType.SHOPPER,
                null,
                "CUSTOMER_ADDRESS_UPDATED",
                "customer_address:" + addressId,
                AuditResult.SUCCESS,
                Map.of(
                        "customerId", customerId.toString(),
                        "stateCode", stateCode,
                        "defaultFlag", defaultFlag),
                now,
                MDC.get("traceId")));
    }

    public void deleteAddress(AuthenticatedActor actor, UUID tenantId, UUID addressId) {
        CustomerProfileService.requireVerifiedShopperActor(actor, tenantId);
        Objects.requireNonNull(addressId, "addressId must not be null");
        Instant now = clock.instant();

        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord customer = lockEligibleCustomer(tenantId, actor.userId());
            CustomerAddressRecord locked = addressRepository
                    .lockByIdAndCustomer(tenantId, customer.id(), addressId)
                    .orElseThrow(() -> CommerceOsException.notFound("Customer address was not found."));
            addressRepository.deleteByIdAndCustomer(tenantId, customer.id(), addressId);

            UUID promotedId = null;
            if (locked.defaultFlag()) {
                Optional<CustomerAddressRecord> replacement =
                        addressRepository.lockEarliestRemainingAddress(tenantId, customer.id());
                if (replacement.isPresent()) {
                    addressRepository.setDefaultFlag(
                            tenantId, customer.id(), replacement.get().id(), true, now);
                    promotedId = replacement.get().id();
                }
            }

            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    "shopper:" + actor.userId(),
                    ActorType.SHOPPER,
                    null,
                    "CUSTOMER_ADDRESS_DELETED",
                    "customer_address:" + addressId,
                    AuditResult.SUCCESS,
                    Map.of(
                            "customerId", customer.id().toString(),
                            "wasDefault", locked.defaultFlag(),
                            "promotedDefaultAddressId", promotedId != null ? promotedId.toString() : "none"),
                    now,
                    MDC.get("traceId")));
            recordMetric("delete");
        });
    }

    static CustomerAddressResponse toResponse(CustomerAddressRecord address) {
        return new CustomerAddressResponse(
                address.id(),
                address.recipientName(),
                address.phone(),
                address.line1(),
                address.line2(),
                address.city(),
                address.stateCode(),
                address.postalCode(),
                address.country(),
                address.defaultFlag(),
                address.version(),
                address.createdAt(),
                address.updatedAt());
    }

    private CustomerRecord lockEligibleCustomer(UUID tenantId, UUID shopperIdentityId) {
        initializationService.ensureCustomerInCurrentTx(tenantId, shopperIdentityId);
        CustomerRecord locked = customerRepository
                .lockByShopperIdentityId(tenantId, shopperIdentityId)
                .orElseThrow(() -> CommerceOsException.notFound("Customer profile was not found."));
        if (locked.isAnonymized()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Anonymized customer account cannot manage addresses.");
        }
        if (!locked.isActive()) {
            throw CommerceOsException.forbidden("Customer account is disabled.");
        }
        return locked;
    }

    private void requireActiveOrRestrictedTenantShared(UUID tenantId) {
        TenantRecord tenant = tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Tenant workspace was not found."));
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Tenant workspace is unavailable for address operations.");
        }
    }

    private void recordMetric(String operation) {
        if (meterRegistry != null) {
            Counter.builder("commerceos.customers.addresses.operations")
                    .tag("operation", operation)
                    .register(meterRegistry)
                    .increment();
        }
    }

    private static ValidatedAddressInput validateCreate(CreateCustomerAddressRequest req) {
        List<FieldViolation> violations = new ArrayList<>();
        String recipient =
                CustomerInputPolicy.normalizeRecipientName(req.recipientName(), "/recipientName", violations);
        String phone = CustomerInputPolicy.normalizePhone(req.phone(), "/phone", true, violations);
        String line1 =
                CustomerInputPolicy.normalizeAddressLine(req.line1(), "/line1", "Address line 1", true, violations);
        String line2 =
                CustomerInputPolicy.normalizeAddressLine(req.line2(), "/line2", "Address line 2", false, violations);
        String city = CustomerInputPolicy.normalizeCity(req.city(), "/city", violations);
        String stateCode = CustomerInputPolicy.normalizeStateCode(req.stateCode(), "/stateCode", violations);
        String postalCode = CustomerInputPolicy.normalizePostalCode(req.postalCode(), "/postalCode", violations);
        String country = CustomerInputPolicy.normalizeCountryCode(req.country(), "/country", violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid delivery address.", violations);
        }
        return new ValidatedAddressInput(recipient, phone, line1, line2, city, stateCode, postalCode, country);
    }

    private static ValidatedPatchInput validateUpdate(UpdateCustomerAddressRequest req) {
        List<FieldViolation> violations = new ArrayList<>();
        String recipient = req.recipientName() != null
                ? CustomerInputPolicy.normalizeRecipientName(req.recipientName(), "/recipientName", violations)
                : null;
        String phone = req.phone() != null
                ? CustomerInputPolicy.normalizePhone(req.phone(), "/phone", true, violations)
                : null;
        String line1 = req.line1() != null
                ? CustomerInputPolicy.normalizeAddressLine(req.line1(), "/line1", "Address line 1", true, violations)
                : null;
        String line2 = (!Boolean.TRUE.equals(req.clearLine2()) && req.line2() != null)
                ? CustomerInputPolicy.normalizeAddressLine(req.line2(), "/line2", "Address line 2", false, violations)
                : null;
        String city = req.city() != null ? CustomerInputPolicy.normalizeCity(req.city(), "/city", violations) : null;
        String stateCode = req.stateCode() != null
                ? CustomerInputPolicy.normalizeStateCode(req.stateCode(), "/stateCode", violations)
                : null;
        String postalCode = req.postalCode() != null
                ? CustomerInputPolicy.normalizePostalCode(req.postalCode(), "/postalCode", violations)
                : null;
        String country = req.country() != null
                ? CustomerInputPolicy.normalizeCountryCode(req.country(), "/country", violations)
                : null;
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid delivery address update.", violations);
        }
        return new ValidatedPatchInput(recipient, phone, line1, line2, city, stateCode, postalCode, country);
    }

    private record ValidatedAddressInput(
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country) {}

    private record ValidatedPatchInput(
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country) {}
}
