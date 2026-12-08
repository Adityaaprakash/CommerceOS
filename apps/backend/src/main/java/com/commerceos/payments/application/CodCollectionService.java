package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.payments.internal.persistence.CodCollectionJdbcRepository;
import com.commerceos.payments.internal.persistence.CodCollectionJdbcRepository.InsertOutcome;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import org.springframework.stereotype.Service;

/**
 * Durable COD collection obligation and financial ledger service managing
 * {@code public.cod_collections} under tenant-scoped {@code FORCE ROW LEVEL SECURITY} and lock
 * ordering {@code tenants FOR SHARE -> orders FOR UPDATE -> cod_collections FOR UPDATE}.
 */
@Service
public class CodCollectionService implements CodCollectionPort {

    public static final String EVENT_COD_DUE = "payments.cod.due.v1";
    public static final String EVENT_COD_COLLECTED = "payments.cod.collected.v1";
    public static final String EVENT_COD_RECONCILED = "payments.cod.reconciled.v1";
    public static final String EVENT_COD_FAILED = "payments.cod.failed.v1";
    public static final String EVENT_COD_RETURNED = "payments.cod.returned.v1";

    private static final int MAX_PAGE_LIMIT = 100;
    private static final Set<OrderStatus> ACTIVE_COLLECTION_ORDER_STATUSES =
            EnumSet.of(OrderStatus.CONFIRMED, OrderStatus.PROCESSING, OrderStatus.COMPLETED);
    private static final Set<OrderStatus> RETURNABLE_ORDER_STATUSES = EnumSet.of(
            OrderStatus.CONFIRMED,
            OrderStatus.PROCESSING,
            OrderStatus.COMPLETED,
            OrderStatus.CANCELLED,
            OrderStatus.RTO_RETURNED);

    private final CodCollectionJdbcRepository codRepository;
    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;

    public CodCollectionService(
            CodCollectionJdbcRepository codRepository,
            OrderPaymentAccessPort orderPaymentAccessPort,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher) {
        this.codRepository = Objects.requireNonNull(codRepository, "codRepository must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
    }

    @Override
    public CodCollectionView createDueCollection(CreateDueCodCollectionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Order order = lockTenantAndOrder(tenantId, orderId, Set.of(OrderStatus.CONFIRMED));
            if (order.grandTotalPaise() != command.expectedAmountPaise()
                    || !order.currency().equalsIgnoreCase(command.currency())) {
                throw CommerceOsException.conflict("COD expected amount or currency does not match order total.");
            }

            Instant dbNow = codRepository.dbClockNow(tenantId);
            CodCollection candidate = CodCollection.createDue(
                    UUID.randomUUID(), tenantId, orderId, order.grandTotalPaise(), order.currency(), dbNow);
            InsertOutcome outcome = codRepository.insertDueIfAbsent(candidate);
            CodCollection persisted = outcome.collection();

            if (!outcome.inserted()) {
                if (persisted.expectedAmountPaise() != order.grandTotalPaise()
                        || !persisted.currency().equalsIgnoreCase(order.currency())
                        || persisted.status() != CodCollectionStatus.DUE) {
                    throw CommerceOsException.of(
                            ApiErrorCode.IDEMPOTENCY_CONFLICT,
                            "Existing COD collection obligation conflicts with requested amount or state.");
                }
                return CodCollectionView.from(persisted, true);
            }

            ActorType actorType = normalizeActorType(command.actorType());
            String actorId = normalizeActorId(command.actorId(), "checkout:" + orderId);
            Map<String, Object> safeMeta = baseMetadata(persisted);
            emitAuditAndOutbox(
                    tenantId,
                    persisted,
                    actorId,
                    actorType,
                    "COD_COLLECTION_CREATED",
                    EVENT_COD_DUE,
                    safeMeta,
                    dbNow,
                    command.correlationId());
            return CodCollectionView.from(persisted, false);
        });
    }

    @Override
    public CodCollectionDetail recordCollected(RecordCodCollectedCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        String actorId = normalizeActorId(command.actorId(), null);
        return executeLifecycleTransition(
                command.tenantId(),
                command.orderId(),
                ACTIVE_COLLECTION_ORDER_STATUSES,
                command.actorType(),
                actorId,
                "COD_COLLECTION_RECORDED",
                EVENT_COD_COLLECTED,
                command.correlationId(),
                (existing, dbNow) -> existing.recordCollected(
                        command.collectedAmountPaise(),
                        command.source(),
                        command.collectionEvidence(),
                        actorId,
                        command.collectedAt() != null ? command.collectedAt() : dbNow,
                        dbNow));
    }

    @Override
    public CodCollectionDetail reconcile(ReconcileCodCollectionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        String actorId = normalizeActorId(command.actorId(), null);
        return executeLifecycleTransition(
                command.tenantId(),
                command.orderId(),
                ACTIVE_COLLECTION_ORDER_STATUSES,
                command.actorType(),
                actorId,
                "COD_COLLECTION_RECONCILED",
                EVENT_COD_RECONCILED,
                command.correlationId(),
                (existing, dbNow) -> {
                    validateReconcileAmountCompatibility(existing, command);
                    return existing.recordReconciled(
                            command.remittanceRef(),
                            actorId,
                            command.reconciledAt() != null ? command.reconciledAt() : dbNow,
                            dbNow);
                });
    }

    private static void validateReconcileAmountCompatibility(
            CodCollection existing, ReconcileCodCollectionCommand command) {
        if (existing.status() != CodCollectionStatus.COLLECTED && existing.status() != CodCollectionStatus.RECONCILED) {
            // Defer non-COLLECTED state failures to domain recordReconciled (409 INVALID_TRANSITION).
            return;
        }
        if (command.expectedCollectedAmountPaise() != null
                && !Objects.equals(existing.collectedAmountPaise(), command.expectedCollectedAmountPaise())) {
            throw CommerceOsException.conflict("Reconciled COD amount ("
                    + command.expectedCollectedAmountPaise()
                    + ") does not match recorded collected amount ("
                    + existing.collectedAmountPaise()
                    + ").");
        }
        if (command.currency() != null && !existing.currency().equalsIgnoreCase(command.currency())) {
            throw CommerceOsException.conflict("Reconciled COD currency does not match order currency.");
        }
    }

    @Override
    public CodCollectionDetail markFailed(FailCodCollectionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        String actorId = normalizeActorId(command.actorId(), "cod-ops:" + command.orderId());
        return executeLifecycleTransition(
                command.tenantId(),
                command.orderId(),
                ACTIVE_COLLECTION_ORDER_STATUSES,
                command.actorType(),
                actorId,
                "COD_COLLECTION_FAILED",
                EVENT_COD_FAILED,
                command.correlationId(),
                (existing, dbNow) -> existing.markFailed(command.failureReason(), dbNow));
    }

    @Override
    public CodCollectionDetail markReturned(ReturnCodCollectionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        String actorId = normalizeActorId(command.actorId(), "cod-ops:" + command.orderId());
        return executeLifecycleTransition(
                command.tenantId(),
                command.orderId(),
                RETURNABLE_ORDER_STATUSES,
                command.actorType(),
                actorId,
                "COD_COLLECTION_RETURNED",
                EVENT_COD_RETURNED,
                command.correlationId(),
                (existing, dbNow) -> existing.markReturned(command.returnReason(), dbNow));
    }

    @Override
    public Optional<CodCollectionView> findByOrderId(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> codRepository.findByOrderId(tenantId, orderId).map(c -> CodCollectionView.from(c, false)));
    }

    @Override
    public Optional<CodCollectionDetail> findDetailByOrderId(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> codRepository.findByOrderId(tenantId, orderId).map(c -> CodCollectionDetail.from(c, false)));
    }

    @Override
    public Optional<CodCollectionDetail> findDetailById(UUID tenantId, UUID collectionId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(collectionId, "collectionId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> codRepository.findById(tenantId, collectionId).map(c -> CodCollectionDetail.from(c, false)));
    }

    @Override
    public CodCollectionPage listByTenant(
            UUID tenantId, CodCollectionStatus status, Instant cursorCreatedAt, UUID cursorId, int limit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        validatePagination(cursorCreatedAt, cursorId, limit);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<CodCollection> rows =
                    codRepository.listByTenant(tenantId, status, cursorCreatedAt, cursorId, limit + 1);
            boolean hasMore = rows.size() > limit;
            List<CodCollection> slice = hasMore ? rows.subList(0, limit) : rows;
            List<CodCollectionDetail> items = slice.stream()
                    .map(row -> CodCollectionDetail.from(row, false))
                    .toList();
            CodCollectionDetail tail = hasMore ? items.getLast() : null;
            return new CodCollectionPage(
                    items, tail == null ? null : tail.createdAt(), tail == null ? null : tail.id(), hasMore);
        });
    }

    private CodCollectionDetail executeLifecycleTransition(
            UUID tenantId,
            UUID orderId,
            Set<OrderStatus> allowedOrderStatuses,
            ActorType rawActorType,
            String actorId,
            String auditAction,
            String outboxEventType,
            String correlationId,
            BiFunction<CodCollection, Instant, CodCollection> transition) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Order order = lockTenantAndOrder(tenantId, orderId, allowedOrderStatuses);
            CodCollection existing = codRepository
                    .lockByOrderIdForUpdate(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("COD collection obligation was not found."));
            if (existing.expectedAmountPaise() != order.grandTotalPaise()
                    || !existing.currency().equalsIgnoreCase(order.currency())) {
                throw CommerceOsException.conflict("COD collection obligation does not match order payable total.");
            }

            Instant dbNow = codRepository.dbClockNow(tenantId);
            CodCollection next = transition.apply(existing, dbNow);
            if (next == existing) {
                return CodCollectionDetail.from(existing, true);
            }

            int updated = codRepository.updateLifecycleState(next, existing.version());
            if (updated != 1) {
                throw CommerceOsException.conflict(
                        "Concurrent modification prevented COD collection state transition.");
            }

            ActorType actorType = normalizeActorType(rawActorType);
            Map<String, Object> safeMeta = transitionMetadata(existing, next);
            emitAuditAndOutbox(
                    tenantId, next, actorId, actorType, auditAction, outboxEventType, safeMeta, dbNow, correlationId);
            return CodCollectionDetail.from(next, false);
        });
    }

    private Order lockTenantAndOrder(UUID tenantId, UUID orderId, Set<OrderStatus> allowedOrderStatuses) {
        tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));
        return requireCodOrderWithStatus(tenantId, orderId, allowedOrderStatuses);
    }

    private Order requireCodOrderWithStatus(UUID tenantId, UUID orderId, Set<OrderStatus> allowedOrderStatuses) {
        Order order = orderPaymentAccessPort
                .lockOrderByIdForUpdate(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
        if (order.paymentMethod() != OrderPaymentMethod.COD) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "COD collection obligations are permitted only for COD orders.");
        }
        if (!allowedOrderStatuses.contains(order.status())) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "COD collection lifecycle action is not permitted when order status is "
                            + order.status().name() + ".");
        }
        return order;
    }

    private void emitAuditAndOutbox(
            UUID tenantId,
            CodCollection collection,
            String actorId,
            ActorType actorType,
            String auditAction,
            String outboxEventType,
            Map<String, Object> safeMeta,
            Instant dbNow,
            String correlationId) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                actorType,
                null,
                auditAction,
                "cod_collection:" + collection.id(),
                AuditResult.SUCCESS,
                safeMeta,
                dbNow,
                correlationId));

        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "CodCollection",
                collection.id().toString(),
                collection.version(),
                outboxEventType,
                1,
                safeMeta,
                dbNow,
                null));
    }

    private static Map<String, Object> baseMetadata(CodCollection collection) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("codCollectionId", collection.id().toString());
        meta.put("orderId", collection.orderId().toString());
        meta.put("status", collection.status().name());
        meta.put("expectedAmountPaise", collection.expectedAmountPaise());
        meta.put("currency", collection.currency());
        return Map.copyOf(meta);
    }

    private static Map<String, Object> transitionMetadata(CodCollection prior, CodCollection next) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("codCollectionId", next.id().toString());
        meta.put("orderId", next.orderId().toString());
        meta.put("priorStatus", prior.status().name());
        meta.put("status", next.status().name());
        meta.put("expectedAmountPaise", next.expectedAmountPaise());
        meta.put("currency", next.currency());
        if (next.collectedAmountPaise() != null) {
            meta.put("collectedAmountPaise", next.collectedAmountPaise());
        }
        if (next.collectionSource() != null) {
            meta.put("collectionSource", next.collectionSource().name());
        }
        if (next.collectionEvidence() != null) {
            meta.put("collectionEvidence", SafeMetadataSanitizer.sanitizeSummary(next.collectionEvidence(), 128));
        }
        if (next.remittanceRef() != null) {
            meta.put("remittanceRef", SafeMetadataSanitizer.sanitizeSummary(next.remittanceRef(), 128));
        }
        if (next.failureReason() != null) {
            meta.put("failureReason", SafeMetadataSanitizer.sanitizeSummary(next.failureReason(), 128));
        }
        if (next.returnReason() != null) {
            meta.put("returnReason", SafeMetadataSanitizer.sanitizeSummary(next.returnReason(), 128));
        }
        return Map.copyOf(meta);
    }

    private static void validatePagination(Instant cursorCreatedAt, UUID cursorId, int limit) {
        if (limit < 1 || limit > MAX_PAGE_LIMIT) {
            throw CommerceOsException.validationFailed(
                    "Pagination limit must be between 1 and " + MAX_PAGE_LIMIT + ".",
                    List.of(new FieldViolation("/limit", "Must be between 1 and " + MAX_PAGE_LIMIT, "OUT_OF_RANGE")));
        }
        if ((cursorCreatedAt == null) != (cursorId == null)) {
            throw CommerceOsException.validationFailed(
                    "Cursor timestamp and cursor ID must both be provided together.",
                    List.of(new FieldViolation(
                            "/cursor", "Both cursorCreatedAt and cursorId are required together", "INVALID_CURSOR")));
        }
    }

    private static ActorType normalizeActorType(ActorType actorType) {
        return actorType == null || actorType == ActorType.ANONYMOUS ? ActorType.SYSTEM : actorType;
    }

    private static String normalizeActorId(String rawActorId, String fallback) {
        return rawActorId == null || rawActorId.isBlank() ? fallback : rawActorId.trim();
    }
}
