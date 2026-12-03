package com.commerceos.customers.application;

import com.commerceos.customers.application.CustomerDtos.CustomerProfileResponse;
import com.commerceos.customers.application.CustomerDtos.UpdateCustomerProfileRequest;
import com.commerceos.customers.domain.CustomerInputPolicy;
import com.commerceos.customers.domain.CustomerRecord;
import com.commerceos.customers.internal.persistence.CustomerJdbcRepository;
import com.commerceos.identity.application.ShopperIdentityPort;
import com.commerceos.identity.application.ShopperIdentityPort.ShopperIdentityView;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthAudience;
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
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Application service for authenticated shopper account profile retrieval and updates.
 */
@Service
public class CustomerProfileService {

    private final CustomerJdbcRepository customerRepository;
    private final CustomerInitializationService initializationService;
    private final ShopperIdentityPort shopperIdentityPort;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public CustomerProfileService(
            CustomerJdbcRepository customerRepository,
            CustomerInitializationService initializationService,
            ShopperIdentityPort shopperIdentityPort,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.customerRepository = Objects.requireNonNull(customerRepository, "customerRepository must not be null");
        this.initializationService =
                Objects.requireNonNull(initializationService, "initializationService must not be null");
        this.shopperIdentityPort = Objects.requireNonNull(shopperIdentityPort, "shopperIdentityPort must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public CustomerProfileResponse getProfile(AuthenticatedActor actor, UUID tenantId) {
        requireVerifiedShopperActor(actor, tenantId);
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord customer = initializationService.ensureCustomerInCurrentTx(tenantId, actor.userId());
            if (!customer.isActive()) {
                throw CommerceOsException.forbidden("Customer profile is disabled or anonymized.");
            }
            boolean emailVerified = shopperIdentityPort
                    .findShopperById(tenantId, actor.userId())
                    .map(ShopperIdentityView::emailVerified)
                    .orElse(false);
            return toResponse(customer, emailVerified);
        });
    }

    public CustomerProfileResponse updateProfile(
            AuthenticatedActor actor, UUID tenantId, long expectedVersion, UpdateCustomerProfileRequest request) {
        requireVerifiedShopperActor(actor, tenantId);
        Objects.requireNonNull(request, "request must not be null");

        ValidatedProfileUpdate clean = validateProfileUpdate(request);
        Instant now = clock.instant();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            initializationService.ensureCustomerInCurrentTx(tenantId, actor.userId());
            CustomerRecord locked = lockUpdatableCustomer(tenantId, actor.userId(), expectedVersion);

            String nextName = Objects.requireNonNullElse(clean.displayName(), locked.displayName());
            String nextPhone = resolveNextPhone(request, clean.phone(), locked.phone());
            boolean nextConsent = Objects.requireNonNullElse(request.marketingConsent(), locked.marketingConsent());

            int updated = customerRepository.updateProfileWithVersion(
                    tenantId, locked.id(), nextName, nextPhone, nextConsent, expectedVersion, now);
            if (updated != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent customer profile update detected.");
            }

            if (clean.displayName() != null && !clean.displayName().equals(locked.displayName())) {
                shopperIdentityPort.syncDisplayNameIfActive(tenantId, actor.userId(), nextName, now);
            }

            auditProfileUpdate(
                    actor.userId(),
                    tenantId,
                    locked.id(),
                    clean,
                    Boolean.TRUE.equals(request.clearPhone()),
                    nextConsent,
                    now);
            recordProfileUpdatedMetric();

            CustomerRecord refreshed =
                    customerRepository.findById(tenantId, locked.id()).orElseThrow();
            boolean emailVerified = shopperIdentityPort
                    .findShopperById(tenantId, actor.userId())
                    .map(ShopperIdentityView::emailVerified)
                    .orElse(false);
            return toResponse(refreshed, emailVerified);
        });
    }

    private CustomerRecord lockUpdatableCustomer(UUID tenantId, UUID shopperIdentityId, long expectedVersion) {
        CustomerRecord locked = customerRepository
                .lockByShopperIdentityId(tenantId, shopperIdentityId)
                .orElseThrow(() -> CommerceOsException.notFound("Customer profile was not found."));
        if (locked.isAnonymized()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Anonymized customer profile cannot be updated.");
        }
        if (!locked.isActive()) {
            throw CommerceOsException.forbidden("Customer profile is disabled.");
        }
        if (locked.version() != expectedVersion) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "Customer profile version mismatch; reload and retry.");
        }
        return locked;
    }

    private static ValidatedProfileUpdate validateProfileUpdate(UpdateCustomerProfileRequest request) {
        List<FieldViolation> violations = new ArrayList<>();
        String cleanName = request.displayName() != null
                ? CustomerInputPolicy.normalizeDisplayName(request.displayName(), "/displayName", true, violations)
                : null;
        if (cleanName != null && cleanName.length() < 2) {
            violations.add(
                    new FieldViolation("/displayName", "Display name must be at least 2 characters.", "MIN_LENGTH"));
        }
        String cleanPhone = !Boolean.TRUE.equals(request.clearPhone()) && request.phone() != null
                ? CustomerInputPolicy.normalizePhone(request.phone(), "/phone", true, violations)
                : null;
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid profile update payload.", violations);
        }
        return new ValidatedProfileUpdate(cleanName, cleanPhone);
    }

    private static String resolveNextPhone(
            UpdateCustomerProfileRequest request, String cleanPhone, String existingPhone) {
        if (Boolean.TRUE.equals(request.clearPhone())) {
            return null;
        }
        return cleanPhone != null ? cleanPhone : existingPhone;
    }

    private void auditProfileUpdate(
            UUID shopperIdentityId,
            UUID tenantId,
            UUID customerId,
            ValidatedProfileUpdate clean,
            boolean clearedPhone,
            boolean nextConsent,
            Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "shopper:" + shopperIdentityId,
                ActorType.SHOPPER,
                null,
                "CUSTOMER_PROFILE_UPDATED",
                "customer:" + customerId,
                AuditResult.SUCCESS,
                Map.of(
                        "nameUpdated",
                        clean.displayName() != null,
                        "phoneUpdated",
                        clearedPhone || clean.phone() != null,
                        "marketingConsent",
                        nextConsent),
                now,
                MDC.get("traceId")));
    }

    private void recordProfileUpdatedMetric() {
        if (meterRegistry != null) {
            Counter.builder("commerceos.customers.profile.updated")
                    .register(meterRegistry)
                    .increment();
        }
    }

    private record ValidatedProfileUpdate(String displayName, String phone) {}

    static CustomerProfileResponse toResponse(CustomerRecord c, boolean emailVerified) {
        return new CustomerProfileResponse(
                c.id(),
                c.normalizedEmail(),
                c.displayName(),
                c.phone(),
                c.marketingConsent(),
                emailVerified,
                c.status(),
                c.version(),
                c.createdAt(),
                c.updatedAt());
    }

    private void requireActiveOrRestrictedTenantShared(UUID tenantId) {
        TenantRecord tenant = tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Tenant workspace was not found."));
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Tenant workspace is unavailable for account operations.");
        }
    }

    static void requireVerifiedShopperActor(AuthenticatedActor actor, UUID tenantId) {
        if (actor == null || !actor.isFullyAuthenticated()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Authenticated shopper session is required.");
        }
        if (actor.audience() != AuthAudience.SHOPPER) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Shopper authentication audience is required.");
        }
        if (tenantId == null || !tenantId.equals(actor.tenantId())) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Shopper session tenant does not match storefront tenant.");
        }
    }
}
