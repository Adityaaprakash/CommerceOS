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
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Durable COD collection obligation service managing {@code public.cod_collections} inside the
 * {@code payments} module without gateway dependencies.
 */
@Service
public class CodCollectionService implements CodCollectionPort {

    public static final String EVENT_COD_DUE = "payments.cod.due.v1";

    private final CodCollectionJdbcRepository codRepository;
    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;

    public CodCollectionService(
            CodCollectionJdbcRepository codRepository,
            OrderPaymentAccessPort orderPaymentAccessPort,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher) {
        this.codRepository = Objects.requireNonNull(codRepository, "codRepository must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
    }

    @Override
    public CodCollectionView createDueCollection(CreateDueCodCollectionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        Order order = orderPaymentAccessPort
                .findOrderWithinTenant(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
        if (order.paymentMethod() != OrderPaymentMethod.COD) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "COD collection obligations are permitted only for COD orders.");
        }
        if (order.status() != OrderStatus.CONFIRMED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "COD collection obligation requires a CONFIRMED COD order (status="
                            + order.status().name() + ").");
        }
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
        Map<String, Object> safeMeta = Map.of(
                "codCollectionId", persisted.id().toString(),
                "orderId", orderId.toString(),
                "status", persisted.status().name(),
                "expectedAmountPaise", persisted.expectedAmountPaise(),
                "currency", persisted.currency());

        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                actorType,
                null,
                "COD_COLLECTION_CREATED",
                "cod_collection:" + persisted.id(),
                AuditResult.SUCCESS,
                safeMeta,
                dbNow,
                command.correlationId()));

        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "CodCollection",
                persisted.id().toString(),
                persisted.version(),
                EVENT_COD_DUE,
                1,
                safeMeta,
                dbNow,
                null));

        return CodCollectionView.from(persisted, false);
    }

    @Override
    public Optional<CodCollectionView> findByOrderId(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> codRepository.findByOrderId(tenantId, orderId).map(c -> CodCollectionView.from(c, false)));
    }

    private static ActorType normalizeActorType(ActorType actorType) {
        return actorType == null || actorType == ActorType.ANONYMOUS ? ActorType.SYSTEM : actorType;
    }

    private static String normalizeActorId(String rawActorId, String fallback) {
        return rawActorId == null || rawActorId.isBlank() ? fallback : rawActorId.trim();
    }
}
