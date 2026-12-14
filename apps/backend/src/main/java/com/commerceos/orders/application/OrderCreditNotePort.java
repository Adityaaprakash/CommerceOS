package com.commerceos.orders.application;

import com.commerceos.orders.application.OrderCreditNoteDtos.RefundCreditNoteReconciliationResponse;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.CreditNoteItemTarget;
import com.commerceos.orders.domain.RefundCreditNoteLink;
import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Cross-module contract exposed by {@code orders} allowing {@code payments} to reconcile settled
 * refunds against immutable dispatch invoices and render private credit note PDFs outside
 * database write locks.
 */
public interface OrderCreditNotePort {

    IssuedCreditNotes issueCreditNotesForRefundInTx(IssueCreditNotesCommand command);

    void ensureCreditNotePdfsReady(UUID tenantId, List<UUID> creditNoteIds);

    RefundCreditNoteReconciliationResponse buildRefundCreditNoteReconciliation(
            UUID tenantId,
            UUID orderId,
            UUID refundId,
            long refundAmountPaise,
            boolean idempotentReplay,
            ActorType actorType,
            String actorId);

    record IssueCreditNotesCommand(
            UUID tenantId,
            UUID orderId,
            UUID refundId,
            String operationKey,
            long totalRefundAmountPaise,
            String refundChannel,
            String reasonCode,
            String reason,
            ActorType actorType,
            String actorId,
            String correlationId,
            List<CreditNoteItemTarget> itemTargets,
            long shippingAmountPaise,
            long codFeeAmountPaise,
            long orderAdjustmentAmountPaise,
            Instant dbNow) {

        public IssueCreditNotesCommand {
            Objects.requireNonNull(tenantId, "tenantId must not be null");
            Objects.requireNonNull(orderId, "orderId must not be null");
            Objects.requireNonNull(refundId, "refundId must not be null");
            if (operationKey == null || operationKey.isBlank()) {
                throw new IllegalArgumentException("operationKey must not be blank");
            }
            Objects.requireNonNull(dbNow, "dbNow must not be null");
            itemTargets = itemTargets == null ? List.of() : List.copyOf(itemTargets);
        }
    }

    record IssuedCreditNotes(
            List<UUID> creditNoteIds,
            List<RefundCreditNoteLink> links,
            long totalCreditedPaise,
            long unallocatedPreDispatchAmountPaise,
            boolean newlyCreated) {

        public IssuedCreditNotes {
            creditNoteIds = creditNoteIds == null ? List.of() : List.copyOf(creditNoteIds);
            links = links == null ? List.of() : List.copyOf(links);
        }

        public static IssuedCreditNotes empty(long refundAmountPaise) {
            return new IssuedCreditNotes(List.of(), List.of(), 0L, Math.max(0L, refundAmountPaise), false);
        }
    }
}
