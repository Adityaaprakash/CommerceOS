package com.commerceos.inventory.application;

import com.commerceos.inventory.domain.InventoryBalance;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.LowStockAlertPolicy;
import com.commerceos.inventory.domain.LowStockAlertPolicy.AlertTransition;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Centralized transactional outbox publisher for {@code inventory.low_stock.v1} alerts triggered
 * when sellable available inventory transitions from non-low ({@code false}) to low
 * ({@code available <= threshold}).
 *
 * <p>Uses Spring {@link TransactionSynchronization#beforeCommit(boolean)} inside the active
 * PostgreSQL transaction so intermediate sub-threshold dips followed by same-transaction recovery
 * never emit false alerts, while preserving 100% atomic rollback with DB mutations.
 */
@Service
public class LowStockAlertCoordinator {

    private static final String AGGREGATE_TYPE = "INVENTORY_ITEM";
    private static final int SCHEMA_VERSION = 1;
    private static final Object TX_BUFFER_RESOURCE_KEY = new Object();

    private final OutboxPublisher outboxPublisher;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MeterRegistry meterRegistry;

    public LowStockAlertCoordinator(
            OutboxPublisher outboxPublisher,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    private record ItemKey(UUID tenantId, UUID inventoryId) {}

    private static final class TxItemState {
        private final boolean initialAlertActive;
        private UUID pendingEventId;
        private InventoryItem latestItem;
        private String latestSource;
        private String latestOperationKey;
        private Instant latestDetectedAt;

        private TxItemState(
                boolean initialAlertActive,
                InventoryItem latestItem,
                String latestSource,
                String latestOperationKey,
                Instant latestDetectedAt) {
            this.initialAlertActive = initialAlertActive;
            this.latestItem = latestItem;
            this.latestSource = latestSource;
            this.latestOperationKey = latestOperationKey;
            this.latestDetectedAt = latestDetectedAt;
        }
    }

    public Optional<UUID> recordTransition(
            UUID tenantId,
            boolean previousAlertActive,
            InventoryItem updatedItem,
            String triggerSource,
            String triggerOperationKey,
            Instant detectedAt) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(updatedItem, "updatedItem must not be null");
        Objects.requireNonNull(triggerSource, "triggerSource must not be null");
        Objects.requireNonNull(detectedAt, "detectedAt must not be null");

        AlertTransition stepTransition =
                LowStockAlertPolicy.evaluateTransition(previousAlertActive, updatedItem.balance());

        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            if (!stepTransition.triggered()) {
                return Optional.empty();
            }
            UUID eventId = UUID.randomUUID();
            enqueueEventNow(tenantId, eventId, updatedItem, triggerSource, triggerOperationKey, detectedAt);
            return Optional.of(eventId);
        }

        Map<ItemKey, TxItemState> buffer = getOrRegisterTxBuffer();
        ItemKey key = new ItemKey(tenantId, updatedItem.id());
        TxItemState state = buffer.computeIfAbsent(
                key,
                ignored -> new TxItemState(
                        previousAlertActive, updatedItem, triggerSource, triggerOperationKey, detectedAt));
        state.latestItem = updatedItem;
        state.latestSource = triggerSource;
        state.latestOperationKey = triggerOperationKey;
        state.latestDetectedAt = detectedAt;

        if (stepTransition.triggered()) {
            if (state.pendingEventId == null) {
                state.pendingEventId = UUID.randomUUID();
            }
            return Optional.of(state.pendingEventId);
        }
        return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    private Map<ItemKey, TxItemState> getOrRegisterTxBuffer() {
        Object existing = TransactionSynchronizationManager.getResource(TX_BUFFER_RESOURCE_KEY);
        if (existing != null) {
            return (Map<ItemKey, TxItemState>) existing;
        }
        Map<ItemKey, TxItemState> created = new LinkedHashMap<>();
        TransactionSynchronizationManager.bindResource(TX_BUFFER_RESOURCE_KEY, created);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                if (readOnly) {
                    return;
                }
                created.entrySet().stream()
                        .sorted(Comparator.comparing(e -> e.getKey().inventoryId()))
                        .forEach(entry -> flushNetTransition(entry.getKey().tenantId(), entry.getValue()));
            }

            @Override
            public void afterCompletion(int status) {
                TransactionSynchronizationManager.unbindResourceIfPossible(TX_BUFFER_RESOURCE_KEY);
            }
        });
        return created;
    }

    private void flushNetTransition(UUID tenantId, TxItemState state) {
        AlertTransition netTransition =
                LowStockAlertPolicy.evaluateTransition(state.initialAlertActive, state.latestItem.balance());
        if (!netTransition.triggered()) {
            return;
        }
        UUID eventId = state.pendingEventId != null ? state.pendingEventId : UUID.randomUUID();
        try (TenantContextHolder.Scope ignored = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            enqueueEventNow(
                    tenantId,
                    eventId,
                    state.latestItem,
                    state.latestSource,
                    state.latestOperationKey,
                    state.latestDetectedAt);
        }
    }

    private void enqueueEventNow(
            UUID tenantId,
            UUID eventId,
            InventoryItem updatedItem,
            String triggerSource,
            String triggerOperationKey,
            Instant detectedAt) {
        InventoryBalance balance = updatedItem.balance();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventVersion", SCHEMA_VERSION);
        payload.put("tenantId", tenantId.toString());
        payload.put("inventoryId", updatedItem.id().toString());
        payload.put("variantId", updatedItem.variantId().toString());
        payload.put("locationId", updatedItem.locationId().toString());
        payload.put("onHand", balance.onHand());
        payload.put("reserved", balance.reserved());
        payload.put("allocated", balance.allocated());
        payload.put("available", balance.available());
        payload.put("quarantine", balance.quarantine());
        payload.put("threshold", balance.threshold());
        payload.put("triggerSource", triggerSource);
        if (triggerOperationKey != null && !triggerOperationKey.isBlank()) {
            payload.put("triggerOperationKey", triggerOperationKey);
        }
        payload.put("detectedAt", detectedAt.toString());

        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                eventId,
                AGGREGATE_TYPE,
                updatedItem.id().toString(),
                updatedItem.version(),
                LowStockAlertPolicy.EVENT_TYPE_LOW_STOCK,
                SCHEMA_VERSION,
                payload,
                detectedAt,
                null));
        recordTriggeredMetric(triggerSource);
    }

    private void recordTriggeredMetric(String triggerSource) {
        if (meterRegistry == null) {
            return;
        }
        String category = "THRESHOLD_UPDATE".equals(triggerSource) ? "threshold" : "mutation";
        Counter.builder("commerceos.inventory.low_stock.triggered")
                .tag("source", category)
                .register(meterRegistry)
                .increment();
    }
}
