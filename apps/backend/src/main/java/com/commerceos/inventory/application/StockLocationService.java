package com.commerceos.inventory.application;

import com.commerceos.inventory.application.InventoryDtos.CreateStockLocationCommand;
import com.commerceos.inventory.application.InventoryDtos.StockLocationListResponse;
import com.commerceos.inventory.application.InventoryDtos.StockLocationResponse;
import com.commerceos.inventory.application.InventoryDtos.StockOriginRequest;
import com.commerceos.inventory.domain.InventoryInputPolicy;
import com.commerceos.inventory.domain.StockLocation;
import com.commerceos.inventory.internal.persistence.StockLocationJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Manages tenant-scoped stock locations and enforces single-active-location invariants in v1.
 */
@Service
public class StockLocationService {

    static final Set<WorkspacePermission> INVENTORY_READ_PERMISSIONS =
            EnumSet.of(WorkspacePermission.INVENTORY_MANAGE, WorkspacePermission.INVENTORY_FULFILMENT_ADJUST);

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantDirectory tenantDirectory;
    private final StockLocationJdbcRepository locationRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public StockLocationService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantDirectory tenantDirectory,
            StockLocationJdbcRepository locationRepository,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.locationRepository = Objects.requireNonNull(locationRepository, "locationRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public StockLocationListResponse listStockLocations(AuthenticatedActor actor, UUID tenantId, Boolean activeFilter) {
        authorizationGuard.requireAnyPermission(actor, tenantId, INVENTORY_READ_PERMISSIONS);
        List<StockLocationResponse> items = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> locationRepository.listByTenant(tenantId, activeFilter).stream()
                        .map(StockLocationService::toResponse)
                        .toList());
        return new StockLocationListResponse(items);
    }

    public StockLocationResponse configureOrigin(
            AuthenticatedActor actor, UUID tenantId, Long expectedVersion, StockOriginRequest request) {
        var workspace = authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.INVENTORY_MANAGE);
        List<FieldViolation> errors = new ArrayList<>();
        String name = InventoryInputPolicy.normalizeScalar(
                request.name(), "/name", "Location name", InventoryInputPolicy.MAX_LOCATION_NAME, true, errors);
        String line1 = InventoryInputPolicy.normalizeScalar(
                request.addressLine1(),
                "/addressLine1",
                "Address line 1",
                InventoryInputPolicy.MAX_ADDRESS_LINE,
                true,
                errors);
        String line2 = InventoryInputPolicy.normalizeScalar(
                request.addressLine2(),
                "/addressLine2",
                "Address line 2",
                InventoryInputPolicy.MAX_ADDRESS_LINE,
                false,
                errors);
        String city = InventoryInputPolicy.normalizeScalar(
                request.city(), "/city", "City", InventoryInputPolicy.MAX_CITY, true, errors);
        String state = InventoryInputPolicy.normalizeStateCode(request.stateCode(), "/stateCode", errors);
        String postal = InventoryInputPolicy.normalizePostalCode(request.postalCode(), "/postalCode", errors);
        String country = InventoryInputPolicy.normalizeCountryCode(request.countryCode(), "/countryCode", errors);
        if (!errors.isEmpty()) {
            throw CommerceOsException.validationFailed("Stock origin validation failed.", errors);
        }
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INVENTORY_MANAGE);
            locationRepository.lockOriginConfiguration(tenantId);
            StockLocation existing = locationRepository.findActive(tenantId).orElse(null);
            Instant now = clock.instant();
            if (existing == null) {
                if (expectedVersion != null) {
                    throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Stock origin does not exist.");
                }
                StockLocation created = new StockLocation(
                        UUID.randomUUID(),
                        tenantId,
                        "origin",
                        name,
                        line1,
                        line2,
                        city,
                        state,
                        postal,
                        country,
                        true,
                        1L,
                        now,
                        now);
                locationRepository.insert(created);
                recordOrigin(workspace.merchantUserId(), created, "STOCK_ORIGIN_CREATED", now);
                return toResponse(created);
            }
            if (expectedVersion == null || existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Stock origin ETag mismatch; reload and retry.");
            }
            StockLocation updated = new StockLocation(
                    existing.id(),
                    tenantId,
                    existing.code(),
                    name,
                    line1,
                    line2,
                    city,
                    state,
                    postal,
                    country,
                    true,
                    existing.version() + 1,
                    existing.createdAt(),
                    now);
            if (locationRepository.updateOrigin(updated, expectedVersion) != 1) {
                throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Stock origin changed concurrently.");
            }
            recordOrigin(workspace.merchantUserId(), updated, "STOCK_ORIGIN_UPDATED", now);
            return toResponse(updated);
        });
    }

    private void recordOrigin(UUID actor, StockLocation location, String action, Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                location.tenantId(),
                actor.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "stock_location:" + location.id(),
                AuditResult.SUCCESS,
                Map.of("version", location.version()),
                now,
                MDC.get("traceId")));
    }

    public StockLocation createStockLocation(CreateStockLocationCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        Instant now = clock.instant();

        List<FieldViolation> violations = new ArrayList<>();
        String code = InventoryInputPolicy.normalizeLocationCode(command.code(), "/code", violations);
        String name = InventoryInputPolicy.normalizeScalar(
                command.name(), "/name", "Location name", InventoryInputPolicy.MAX_LOCATION_NAME, true, violations);
        String line1 = InventoryInputPolicy.normalizeScalar(
                command.addressLine1(),
                "/addressLine1",
                "Address line 1",
                InventoryInputPolicy.MAX_ADDRESS_LINE,
                true,
                violations);
        String line2 = InventoryInputPolicy.normalizeScalar(
                command.addressLine2(),
                "/addressLine2",
                "Address line 2",
                InventoryInputPolicy.MAX_ADDRESS_LINE,
                false,
                violations);
        String city = InventoryInputPolicy.normalizeScalar(
                command.city(), "/city", "City", InventoryInputPolicy.MAX_CITY, true, violations);
        String stateCode = InventoryInputPolicy.normalizeStateCode(command.stateCode(), "/stateCode", violations);
        String postalCode = InventoryInputPolicy.normalizePostalCode(command.postalCode(), "/postalCode", violations);
        String countryCode =
                InventoryInputPolicy.normalizeCountryCode(command.countryCode(), "/countryCode", violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Stock location validation failed.", violations);
        }

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantRecord tenant = tenantDirectory
                    .lockTenantById(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant workspace was not found."));
            if (tenant.status() == TenantStatus.ARCHIVED || tenant.status() == TenantStatus.SUSPENDED) {
                throw CommerceOsException.forbidden(
                        "Stock locations cannot be created for suspended/archived tenants.");
            }
            StockLocation location = new StockLocation(
                    UUID.randomUUID(),
                    tenantId,
                    code,
                    name,
                    line1,
                    line2,
                    city,
                    stateCode,
                    postalCode,
                    countryCode,
                    command.active(),
                    1L,
                    now,
                    now);
            try {
                locationRepository.insert(location);
            } catch (DuplicateKeyException ex) {
                String msg = ex.getMessage();
                if (msg != null && msg.contains("uk_stock_locations_single_active")) {
                    throw CommerceOsException.conflict(
                            "Tenant already has an active stock location in v1; deactivate or switch atomically.");
                }
                throw CommerceOsException.conflict("A stock location with code '" + code + "' already exists.");
            }

            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    "system:inventory",
                    ActorType.SYSTEM,
                    null,
                    "STOCK_LOCATION_CREATED",
                    "stock_location:" + location.id(),
                    AuditResult.SUCCESS,
                    Map.of(
                            "code", location.code(),
                            "stateCode", location.stateCode(),
                            "postalCode", location.postalCode(),
                            "active", location.active()),
                    now,
                    MDC.get("traceId")));
            return location;
        });
    }

    public StockLocation activateStockLocation(UUID tenantId, UUID locationId, long expectedVersion) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(locationId, "locationId must not be null");
        Instant now = clock.instant();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            tenantDirectory
                    .lockTenantById(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant workspace was not found."));
            StockLocation target = locationRepository
                    .lockById(tenantId, locationId)
                    .orElseThrow(() -> CommerceOsException.notFound("Stock location was not found."));
            if (target.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Stock location ETag mismatch; reload and retry.");
            }
            if (!target.active()) {
                locationRepository.deactivateAllActive(tenantId, now);
                int updated = locationRepository.setActiveWithVersion(tenantId, locationId, true, expectedVersion, now);
                if (updated != 1) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED, "Concurrent stock location update detected.");
                }
            }
            StockLocation active = locationRepository
                    .findById(tenantId, locationId)
                    .orElseThrow(() -> CommerceOsException.notFound("Stock location was not found."));
            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    "system:inventory",
                    ActorType.SYSTEM,
                    null,
                    "STOCK_LOCATION_ACTIVATED",
                    "stock_location:" + active.id(),
                    AuditResult.SUCCESS,
                    Map.of("code", active.code(), "version", active.version()),
                    now,
                    MDC.get("traceId")));
            return active;
        });
    }

    public Optional<StockLocation> findActiveLocation(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> locationRepository.findActive(tenantId));
    }

    public Optional<StockLocationResponse> findActiveLocationSnapshot(UUID tenantId) {
        return findActiveLocation(tenantId).map(StockLocationService::toResponse);
    }

    static StockLocationResponse toResponse(StockLocation loc) {
        return new StockLocationResponse(
                loc.id(),
                loc.code(),
                loc.name(),
                loc.addressLine1(),
                loc.addressLine2(),
                loc.city(),
                loc.stateCode(),
                loc.postalCode(),
                loc.countryCode(),
                loc.active(),
                loc.version(),
                loc.createdAt(),
                loc.updatedAt());
    }
}
