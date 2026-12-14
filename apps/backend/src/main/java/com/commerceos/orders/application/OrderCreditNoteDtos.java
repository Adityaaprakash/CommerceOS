package com.commerceos.orders.application;

import com.commerceos.orders.application.OrderInvoiceDtos.OrderInvoiceResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI-ready DTOs for credit note issuance, refund-to-invoice reconciliation, and private
 * signed PDF downloads.
 */
public final class OrderCreditNoteDtos {

    private OrderCreditNoteDtos() {}

    public record RefundCreditNoteLinkSummary(
            UUID id,
            UUID refundId,
            UUID originalInvoiceId,
            String originalInvoiceNumber,
            UUID creditNoteId,
            String creditNoteNumber,
            long amountPaise,
            String currency,
            Instant createdAt) {}

    public record OriginalInvoiceBalanceSummary(
            UUID invoiceId,
            String invoiceNumber,
            UUID shipmentId,
            long originalGrandTotalPaise,
            long totalCreditedPaise,
            long remainingCreditablePaise) {}

    public record OrderCreditNoteListResponse(
            UUID orderId,
            String orderDisplayNumber,
            long totalInvoicedPaise,
            long totalCreditedPaise,
            long remainingCreditablePaise,
            List<OrderInvoiceResponse> creditNotes,
            List<RefundCreditNoteLinkSummary> refundLinks,
            List<OriginalInvoiceBalanceSummary> invoiceBalances) {}

    public record RefundCreditNoteReconciliationResponse(
            UUID refundId,
            UUID orderId,
            String orderDisplayNumber,
            long refundAmountPaise,
            long totalCreditedPaise,
            long unallocatedPreDispatchAmountPaise,
            String currency,
            boolean idempotentReplay,
            List<OrderInvoiceResponse> creditNotes,
            List<RefundCreditNoteLinkSummary> refundLinks) {}
}
