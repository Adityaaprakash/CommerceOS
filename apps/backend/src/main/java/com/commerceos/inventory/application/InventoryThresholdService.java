package com.commerceos.inventory.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.VariantSummary;
import com.commerceos.inventory.application.InventoryDtos.InventoryItemResponse;
import com.commerceos.inventory.application.InventoryDtos.UpdateInventoryThresholdRequest;
import com.commerceos.inventory.domain.InventoryBalance;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.LowStockAlertPolicy;
import com.commerceos.inventory.domain.LowStockAlertPolicy.AlertTransition;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository.InventoryItemWithLocation;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Updates low-stock thresholds on existing inventory items under {@code INVENTORY_MANAGE} RBAC,
 * {@code If-Match} optimistic locking, and immediate low-stock episode evaluation without
 * fabricating synthetic stock movements.
 */
@Service
public class InventoryThresholdService {

    private static final String TRIGGER_SOURCE_THRESHOLD = "THRESHOLD_UPDATE";

    private final MerchantAuthorizationGuard authorizationGuard;
    private final InventoryItemJdbcRepository itemRepository;
    private final LowStockAlertCoordinator lowStockAlertCoordinator;
    private final CatalogReadFacade catalogReadFacade;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public InventoryThresholdService(
            MerchantAuthorizationGuard authorizationGuard,
            InventoryItemJdbcRepository itemRepository,
            LowStockAlertCoordinator lowStockAlertCoordinator,
            CatalogReadFacade catalogReadFacade,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.itemRepository = Objects.requireNonNull(itemRepository, "itemRepository must not be null");
        this.lowStockAlertCoordinator =
                Objects.requireNonNull(lowStockAlertCoordinator, "lowStockAlertCoordinator must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public InventoryItemResponse updateThreshold(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID inventoryId,
            long expectedVersion,
            UpdateInventoryThresholdRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(inventoryId, "inventoryId must not be null");
        if (request == null || request.threshold() == null) {
            throw CommerceOsException.validationFailed(
                    "Threshold value is required.",
                    List.of(new FieldViolation("/threshold", "Threshold is required.", "REQUIRED")));
        }
        int newThreshold = request.threshold();
        if (newThreshold < 0) {
            throw CommerceOsException.validationFailed(
                    "Invalid stock threshold.",
                    List.of(new FieldViolation("/threshold", "threshold cannot be negative.", "OUT_OF_RANGE")));
        }

        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.INVENTORY_MANAGE);

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INVENTORY_MANAGE);

            List<InventoryItem> locked = itemRepository.lockByIdsAscending(tenantId, List.of(inventoryId));
            if (locked.isEmpty()) {
                throw CommerceOsException.notFound("Inventory item was not found.");
            }
            InventoryItem current = locked.getFirst();
            if (current.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED,
                        "Inventory item ETag mismatch; reload and retry with current If-Match version.");
            }

            InventoryBalance nextBalance = new InventoryBalance(
                    current.balance().onHand(),
                    current.balance().reserved(),
                    current.balance().allocated(),
                    current.balance().quarantine(),
                    newThreshold);
            AlertTransition transition =
                    LowStockAlertPolicy.evaluateTransition(current.lowStockAlertActive(), nextBalance);
            Instant now = clock.instant();

            int updatedRows = itemRepository.applyBalanceUpdate(
                    tenantId, current.id(), expectedVersion, nextBalance, transition.nextAlertActive(), now);
            if (updatedRows != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED,
                        "Inventory item ETag mismatch; reload and retry with current If-Match version.");
            }

            InventoryItem updatedItem = new InventoryItem(
                    current.id(),
                    current.tenantId(),
                    current.variantId(),
                    current.locationId(),
                    nextBalance,
                    transition.nextAlertActive(),
                    current.version() + 1L,
                    current.createdAt(),
                    now);
            String operationKey = "threshold:" + updatedItem.id() + ":v" + updatedItem.version();
            UUID lowStockEventId = lowStockAlertCoordinator
                    .recordTransition(
                            tenantId,
                            current.lowStockAlertActive(),
                            updatedItem,
                            TRIGGER_SOURCE_THRESHOLD,
                            operationKey,
                            now)
                    .orElse(null);

            recordAudit(tenantId, workspace.merchantUserId(), current, updatedItem, transition, lowStockEventId, now);

            InventoryItemWithLocation view = itemRepository
                    .findViewById(tenantId, inventoryId)
                    .orElseThrow(() -> CommerceOsException.notFound("Inventory item was not found."));
            Map<UUID, VariantSummary> summaries =
                    catalogReadFacade.findVariantSummariesByIds(tenantId, List.of(updatedItem.variantId()));
            return InventoryQueryService.toItemResponse(view, summaries.get(updatedItem.variantId()));
        });
    }

    private void recordAudit(
            UUID tenantId,
            UUID merchantUserId,
            InventoryItem previous,
            InventoryItem updated,
            AlertTransition transition,
            UUID lowStockEventId,
            Instant occurredAt) {
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("previousThreshold", previous.balance().threshold());
        diff.put("newThreshold", updated.balance().threshold());
        diff.put("available", updated.available());
        diff.put("lowStock", updated.isLowStock());
        diff.put("lowStockAlertActive", updated.lowStockAlertActive());
        diff.put("lowStockAlertTriggered", transition.triggered());
        if (lowStockEventId != null) {
            diff.put("lowStockEventId", lowStockEventId.toString());
        }
        diff.put("version", updated.version());

        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                merchantUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                "INVENTORY_THRESHOLD_UPDATED",
                "inventory:" + updated.id(),
                AuditResult.SUCCESS,
                diff,
                occurredAt,
                MDC.get("traceId")));
    }
}
