package com.commerceos.inventory.application;

import com.commerceos.inventory.application.InventoryDtos.CreateStockAdjustmentRequest;
import com.commerceos.inventory.application.InventoryDtos.InventoryAdjustmentResponse;
import com.commerceos.inventory.application.InventoryDtos.StockMutationEntry;
import com.commerceos.inventory.application.InventoryMutationService.AppliedStockMutation;
import com.commerceos.inventory.domain.InventoryAdjustmentPolicy;
import com.commerceos.inventory.domain.InventoryAdjustmentPolicy.ValidatedAdjustment;
import com.commerceos.inventory.domain.InventoryAdjustmentReason;
import com.commerceos.inventory.domain.InventoryAdjustmentRecord;
import com.commerceos.inventory.domain.InventoryBalance;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.StockMovement;
import com.commerceos.inventory.internal.persistence.InventoryAdjustmentJdbcRepository;
import com.commerceos.inventory.internal.persistence.InventoryAdjustmentJdbcRepository.AdjustmentReplayView;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Merchant-facing manual inventory adjustment service enforcing RBAC role scoping ({@code INVENTORY_MANAGE}
 * vs scoped {@code INVENTORY_FULFILMENT_ADJUST}), commitment floor invariants, immutable ledger
 * writes, whole-adjustment {@code operationKey} + canonical request-hash idempotency, low-stock
 * outbox emission, and fail-closed audit recording.
 */
@Service
public class InventoryAdjustmentService {

    private static final String REFERENCE_TYPE_ADJUSTMENT = "INVENTORY_ADJUSTMENT";
    private static final String MOVEMENT_OP_KEY_PREFIX = "adj:";

    private final MerchantAuthorizationGuard authorizationGuard;
    private final InventoryAdjustmentJdbcRepository adjustmentRepository;
    private final InventoryItemJdbcRepository itemRepository;
    private final InventoryMutationService mutationService;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final MeterRegistry meterRegistry;

    public InventoryAdjustmentService(
            MerchantAuthorizationGuard authorizationGuard,
            InventoryAdjustmentJdbcRepository adjustmentRepository,
            InventoryItemJdbcRepository itemRepository,
            InventoryMutationService mutationService,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.adjustmentRepository =
                Objects.requireNonNull(adjustmentRepository, "adjustmentRepository must not be null");
        this.itemRepository = Objects.requireNonNull(itemRepository, "itemRepository must not be null");
        this.mutationService = Objects.requireNonNull(mutationService, "mutationService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public InventoryAdjustmentResponse adjustStock(
            AuthenticatedActor actor, UUID tenantId, CreateStockAdjustmentRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (request == null) {
            throw CommerceOsException.validationFailed("Adjustment request payload is required.", List.of());
        }

        ValidatedAdjustment validated = InventoryAdjustmentPolicy.validateAndBuild(
                request.inventoryId(),
                request.reasonCode(),
                request.quantityDelta(),
                request.bucket(),
                request.reason(),
                request.operationKey());

        AuthorizedMerchantWorkspace workspace = authorizationGuard.requireAnyPermission(
                actor, tenantId, StockLocationService.INVENTORY_READ_PERMISSIONS);
        WorkspacePermission requiredPermission = resolveRequiredPermission(validated);
        enforceScopedPermission(workspace, tenantId, validated, requiredPermission);

        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                        tenantId, workspace.merchantUserId(), requiredPermission);

                Optional<InventoryAdjustmentResponse> preLockReplay = resolveReplayIfPresent(tenantId, validated);
                if (preLockReplay.isPresent()) {
                    return preLockReplay.get();
                }

                if (itemRepository
                        .lockByIdsAscending(tenantId, List.of(validated.inventoryId()))
                        .isEmpty()) {
                    throw CommerceOsException.notFound("Inventory item " + validated.inventoryId() + " was not found.");
                }

                // Re-check after acquiring inventory_items lock so concurrent identical retries
                // do not falsely fail on exhausted stock before adjustmentRepository insert.
                Optional<InventoryAdjustmentResponse> postLockReplay = resolveReplayIfPresent(tenantId, validated);
                if (postLockReplay.isPresent()) {
                    return postLockReplay.get();
                }

                UUID adjustmentId = UUID.randomUUID();
                StockMutationEntry entry = new StockMutationEntry(
                        validated.inventoryId(),
                        validated.reasonCode().movementType(),
                        validated.delta().deltaOnHand(),
                        validated.delta().deltaReserved(),
                        validated.delta().deltaAllocated(),
                        validated.delta().deltaQuarantine(),
                        REFERENCE_TYPE_ADJUSTMENT,
                        adjustmentId,
                        MOVEMENT_OP_KEY_PREFIX + adjustmentId,
                        validated.reason());
                AppliedStockMutation applied = mutationService
                        .applyMutationsWithDetailsAtomically(
                                tenantId,
                                ActorType.MERCHANT_USER,
                                workspace.merchantUserId().toString(),
                                List.of(entry))
                        .getFirst();

                InventoryItem updated = applied.updatedItem();
                StockMovement movement = applied.movement();
                Instant occurredAt = movement.occurredAt();

                InventoryAdjustmentRecord adjustmentRecord = new InventoryAdjustmentRecord(
                        adjustmentId,
                        tenantId,
                        updated.id(),
                        movement.id(),
                        validated.reasonCode(),
                        validated.operationKey(),
                        validated.canonicalRequestHash(),
                        workspace.merchantUserId().toString(),
                        updated.version(),
                        updated.balance().threshold(),
                        updated.lowStockAlertActive(),
                        applied.lowStockAlertTriggered(),
                        applied.lowStockEventId(),
                        occurredAt);
                adjustmentRepository.insert(adjustmentRecord);

                recordSuccessAudit(tenantId, workspace.merchantUserId(), adjustmentRecord, applied);
                recordAdjustmentMetric(validated.reasonCode(), "applied");
                return toCreatedResponse(adjustmentRecord, applied);
            });
        } catch (DuplicateKeyException ex) {
            recordAdjustmentMetric(validated.reasonCode(), "conflict");
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Operation key '" + validated.operationKey() + "' was already used with a different payload.");
        }
    }

    private Optional<InventoryAdjustmentResponse> resolveReplayIfPresent(UUID tenantId, ValidatedAdjustment validated) {
        Optional<AdjustmentReplayView> existingOpt =
                adjustmentRepository.findReplayViewByOperationKey(tenantId, validated.operationKey());
        if (existingOpt.isEmpty()) {
            return Optional.empty();
        }
        AdjustmentReplayView existing = existingOpt.get();
        if (!existing.adjustment().requestHash().equals(validated.canonicalRequestHash())) {
            recordAdjustmentMetric(validated.reasonCode(), "conflict");
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Operation key '" + validated.operationKey() + "' was already used with a different payload.");
        }
        recordAdjustmentMetric(validated.reasonCode(), "replay");
        return Optional.of(toReplayResponse(existing));
    }

    private void enforceScopedPermission(
            AuthorizedMerchantWorkspace workspace,
            UUID tenantId,
            ValidatedAdjustment validated,
            WorkspacePermission requiredPermission) {
        if (workspace.effectivePermissions().contains(requiredPermission)) {
            return;
        }
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("reasonCode", validated.reasonCode().name());
        diff.put("requiredPermission", requiredPermission.name());
        diff.put("role", workspace.systemRole().name());
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                workspace.merchantUserId().toString(),
                ActorType.MERCHANT_USER,
                null,
                "INVENTORY_ADJUSTMENT_DENIED",
                "inventory:" + validated.inventoryId(),
                AuditResult.DENIED,
                diff,
                null,
                MDC.get("traceId")));
        throw CommerceOsException.forbidden(
                "Missing required permission '" + requiredPermission.name() + "' for this inventory adjustment.");
    }

    private static WorkspacePermission resolveRequiredPermission(ValidatedAdjustment validated) {
        return switch (validated.reasonCode()) {
            case DAMAGE_WRITE_OFF -> WorkspacePermission.INVENTORY_FULFILMENT_ADJUST;
            case QUARANTINE_MOVE ->
                validated.delta().deltaOnHand() < 0
                        ? WorkspacePermission.INVENTORY_FULFILMENT_ADJUST
                        : WorkspacePermission.INVENTORY_MANAGE;
            case RESTOCK, COUNT_CORRECTION -> WorkspacePermission.INVENTORY_MANAGE;
        };
    }

    private void recordSuccessAudit(
            UUID tenantId, UUID merchantUserId, InventoryAdjustmentRecord record, AppliedStockMutation applied) {
        InventoryBalance balance = applied.updatedItem().balance();
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("adjustmentId", record.id().toString());
        diff.put("movementId", record.movementId().toString());
        diff.put("reasonCode", record.reasonCode().name());
        diff.put("operationKey", record.operationKey());
        diff.put("reason", applied.movement().reason());
        diff.put("deltaOnHand", applied.movement().delta().deltaOnHand());
        diff.put("deltaQuarantine", applied.movement().delta().deltaQuarantine());
        diff.put("resultingOnHand", balance.onHand());
        diff.put("resultingAvailable", balance.available());
        diff.put("resultingQuarantine", balance.quarantine());
        diff.put("threshold", balance.threshold());
        diff.put("lowStock", applied.updatedItem().isLowStock());
        diff.put("lowStockAlertTriggered", record.lowStockAlertTriggered());
        if (record.lowStockEventId() != null) {
            diff.put("lowStockEventId", record.lowStockEventId().toString());
        }
        diff.put("version", record.inventoryVersionAfter());

        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                merchantUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                "INVENTORY_ADJUSTED",
                "inventory:" + record.inventoryId(),
                AuditResult.SUCCESS,
                diff,
                record.createdAt(),
                MDC.get("traceId")));
    }

    private void recordAdjustmentMetric(InventoryAdjustmentReason reasonCode, String outcome) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("commerceos.inventory.adjustments")
                .tag("reason", reasonCode.name())
                .tag("outcome", outcome)
                .register(meterRegistry)
                .increment();
    }

    private static InventoryAdjustmentResponse toCreatedResponse(
            InventoryAdjustmentRecord record, AppliedStockMutation applied) {
        InventoryItem item = applied.updatedItem();
        StockMovement m = applied.movement();
        return new InventoryAdjustmentResponse(
                record.id(),
                m.id(),
                item.id(),
                item.variantId(),
                item.locationId(),
                record.reasonCode(),
                record.operationKey(),
                m.reason(),
                m.delta().deltaOnHand(),
                m.delta().deltaReserved(),
                m.delta().deltaAllocated(),
                m.delta().deltaQuarantine(),
                m.resultingOnHand(),
                m.resultingReserved(),
                m.resultingAllocated(),
                m.resultingQuarantine(),
                item.available(),
                record.thresholdAfter(),
                item.isLowStock(),
                record.lowStockAlertActive(),
                record.lowStockAlertTriggered(),
                record.lowStockEventId(),
                record.inventoryVersionAfter(),
                false,
                m.occurredAt());
    }

    private static InventoryAdjustmentResponse toReplayResponse(AdjustmentReplayView view) {
        InventoryAdjustmentRecord record = view.adjustment();
        StockMovement m = view.movement();
        int available = Math.toIntExact(
                (long) m.resultingOnHand() - (long) m.resultingReserved() - (long) m.resultingAllocated());
        boolean lowStock = available <= record.thresholdAfter();
        return new InventoryAdjustmentResponse(
                record.id(),
                m.id(),
                record.inventoryId(),
                view.variantId(),
                view.locationId(),
                record.reasonCode(),
                record.operationKey(),
                m.reason(),
                m.delta().deltaOnHand(),
                m.delta().deltaReserved(),
                m.delta().deltaAllocated(),
                m.delta().deltaQuarantine(),
                m.resultingOnHand(),
                m.resultingReserved(),
                m.resultingAllocated(),
                m.resultingQuarantine(),
                available,
                record.thresholdAfter(),
                lowStock,
                record.lowStockAlertActive(),
                record.lowStockAlertTriggered(),
                record.lowStockEventId(),
                record.inventoryVersionAfter(),
                true,
                m.occurredAt());
    }
}
