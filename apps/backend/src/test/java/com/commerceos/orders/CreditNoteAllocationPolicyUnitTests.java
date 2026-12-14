package com.commerceos.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.orders.domain.CreditNoteAllocationPolicy;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.AllocatedCreditNote;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.CreditNoteAllocationPlan;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.CreditNoteAllocationRequest;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.CreditNoteItemTarget;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.OriginalInvoiceCandidate;
import com.commerceos.orders.domain.Invoice;
import com.commerceos.orders.domain.InvoiceDocumentKind;
import com.commerceos.orders.domain.InvoiceItem;
import com.commerceos.orders.domain.InvoicePdfStatus;
import com.commerceos.orders.domain.InvoiceType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CreditNoteAllocationPolicyUnitTests {

    private static final UUID TENANT_ID = UUID.randomUUID();
    private static final UUID ORDER_ID = UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    @Test
    void splitsMultiInvoiceRefundDeterministicallyWithHistoricalGstPreservation() {
        UUID orderItemA = UUID.randomUUID();
        UUID orderItemB = UUID.randomUUID();

        // Invoice 1: SKU-A qty 1 (taxable 10000, CGST 900, SGST 900, total 11800) + shipping 5000 (taxable 5000, CGST
        // 450, SGST 450, shipping gross 5900) -> grand total 17700
        Invoice inv1 = invoice(
                UUID.randomUUID(), "INV-2026-00001", 10000, 0, 5000, 0, 0, 15000, 1350, 1350, 0, 0, 2700, 17700);
        InvoiceItem inv1ItemA = item(inv1.id(), orderItemA, 1, 10000, 0, 10000, 900, 900, 0, 0, 1800, 11800);

        // Invoice 2: SKU-B qty 2 (taxable 20000, CGST 1800, SGST 1800, total 23600)
        Invoice inv2 =
                invoice(UUID.randomUUID(), "INV-2026-00002", 20000, 0, 0, 0, 0, 20000, 1800, 1800, 0, 0, 3600, 23600);
        InvoiceItem inv2ItemB = item(inv2.id(), orderItemB, 2, 20000, 0, 20000, 1800, 1800, 0, 0, 3600, 23600);

        CreditNoteAllocationPlan plan = CreditNoteAllocationPolicy.allocate(
                List.of(
                        new OriginalInvoiceCandidate(inv1, List.of(inv1ItemA), List.of(), List.of()),
                        new OriginalInvoiceCandidate(inv2, List.of(inv2ItemB), List.of(), List.of())),
                new CreditNoteAllocationRequest(
                        23600L,
                        List.of(
                                new CreditNoteItemTarget(orderItemA, 1, 11800L),
                                new CreditNoteItemTarget(orderItemB, 1, 11800L)),
                        0L,
                        0L,
                        0L));

        assertThat(plan.totalCreditedPaise()).isEqualTo(23600L);
        assertThat(plan.unallocatedAmountPaise()).isZero();
        assertThat(plan.allocations()).hasSize(2);

        AllocatedCreditNote cn1 = plan.allocations().get(0);
        assertThat(cn1.originalInvoice().id()).isEqualTo(inv1.id());
        assertThat(cn1.grandTotalPaise()).isEqualTo(11800L);
        assertThat(cn1.cgstPaise()).isEqualTo(900L);
        assertThat(cn1.sgstPaise()).isEqualTo(900L);

        AllocatedCreditNote cn2 = plan.allocations().get(1);
        assertThat(cn2.originalInvoice().id()).isEqualTo(inv2.id());
        assertThat(cn2.grandTotalPaise()).isEqualTo(11800L);
        assertThat(cn2.cgstPaise()).isEqualTo(900L);
        assertThat(cn2.sgstPaise()).isEqualTo(900L);
        assertThat(cn2.lines()).hasSize(1);
        assertThat(cn2.lines().getFirst().quantity()).isEqualTo(1);
    }

    @Test
    void enforcesCumulativeBalanceCapsAcrossMultipleRefundsAndRejectsOverflow() {
        UUID orderItem = UUID.randomUUID();
        Invoice inv =
                invoice(UUID.randomUUID(), "INV-2026-00010", 10000, 0, 0, 0, 0, 10000, 900, 900, 0, 0, 1800, 11800);
        InvoiceItem invItem = item(inv.id(), orderItem, 2, 10000, 0, 10000, 900, 900, 0, 0, 1800, 11800);

        Invoice priorCn = new Invoice(
                UUID.randomUUID(),
                TENANT_ID,
                ORDER_ID,
                null,
                InvoiceType.CREDIT_NOTE,
                InvoiceDocumentKind.CREDIT_NOTE,
                inv.id(),
                "2026",
                "CN-2026-00001",
                "INR",
                5000,
                0,
                0,
                0,
                0,
                5000,
                450,
                450,
                0,
                0,
                900,
                5900,
                "{}",
                "tester",
                NOW,
                InvoicePdfStatus.PENDING,
                null,
                null,
                null,
                null,
                null,
                1L,
                NOW,
                NOW);
        InvoiceItem priorCnItem = item(priorCn.id(), orderItem, 1, 5000, 0, 5000, 450, 450, 0, 0, 900, 5900);

        // Request 9000 when only 5900 remains on inv -> strictly capped to remaining 5900, unallocated = 3100
        CreditNoteAllocationPlan plan = CreditNoteAllocationPolicy.allocate(
                List.of(new OriginalInvoiceCandidate(inv, List.of(invItem), List.of(priorCn), List.of(priorCnItem))),
                new CreditNoteAllocationRequest(
                        9000L, List.of(new CreditNoteItemTarget(orderItem, 1, 9000L)), 0L, 0L, 0L));

        assertThat(plan.totalCreditedPaise()).isEqualTo(5900L);
        assertThat(plan.unallocatedAmountPaise()).isEqualTo(3100L);
        assertThat(plan.allocations()).hasSize(1);
        AllocatedCreditNote cn = plan.allocations().getFirst();
        assertThat(cn.grandTotalPaise()).isEqualTo(5900L);
        assertThat(cn.taxablePaise() + cn.taxPaise()).isEqualTo(5900L);
        assertThat(cn.cgstPaise()).isEqualTo(450L);
        assertThat(cn.sgstPaise()).isEqualTo(450L);
    }

    private static Invoice invoice(
            UUID id,
            String number,
            long subtotal,
            long discount,
            long shipping,
            long shippingDiscount,
            long codFee,
            long taxable,
            long cgst,
            long sgst,
            long utgst,
            long igst,
            long tax,
            long grandTotal) {
        return new Invoice(
                id,
                TENANT_ID,
                ORDER_ID,
                UUID.randomUUID(),
                InvoiceType.INVOICE,
                InvoiceDocumentKind.TAX_INVOICE,
                null,
                "2026",
                number,
                "INR",
                subtotal,
                discount,
                shipping,
                shippingDiscount,
                codFee,
                taxable,
                cgst,
                sgst,
                utgst,
                igst,
                tax,
                grandTotal,
                "{}",
                "tester",
                NOW,
                InvoicePdfStatus.PENDING,
                null,
                null,
                null,
                null,
                null,
                1L,
                NOW,
                NOW);
    }

    private static InvoiceItem item(
            UUID invoiceId,
            UUID orderItemId,
            int qty,
            long subtotal,
            long discount,
            long taxable,
            long cgst,
            long sgst,
            long utgst,
            long igst,
            long tax,
            long lineTotal) {
        return new InvoiceItem(
                UUID.randomUUID(),
                TENANT_ID,
                invoiceId,
                ORDER_ID,
                orderItemId,
                qty,
                "SKU-TEST",
                "Test Product",
                "6109",
                "STANDARD",
                1800,
                subtotal,
                discount,
                taxable,
                cgst,
                sgst,
                utgst,
                igst,
                tax,
                lineTotal,
                NOW);
    }
}
