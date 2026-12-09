package com.commerceos.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.orders.application.InvoicePdfRenderer;
import com.commerceos.orders.domain.Invoice;
import com.commerceos.orders.domain.InvoiceAllocationPolicy;
import com.commerceos.orders.domain.InvoiceAllocationPolicy.AllocatedInvoiceAmounts;
import com.commerceos.orders.domain.InvoiceDocumentKind;
import com.commerceos.orders.domain.InvoiceItem;
import com.commerceos.orders.domain.InvoiceNumber;
import com.commerceos.orders.domain.InvoicePdfStatus;
import com.commerceos.orders.domain.InvoiceType;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderNumber;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Fast domain and rendering unit verification for Phase 7A: shipment state transitions, ADR-009
 * invoice numbering and document kinds, exact-paise multi-partial invoice allocation, and
 * single/multi-page A4 Unicode PDF generation with PDFBox content verification.
 */
class FulfilmentAndInvoiceDomainUnitTests {

    private static final Instant NOW = Instant.parse("2026-12-09T04:30:00Z");

    @Test
    void shipmentStateMachineEnforcesForwardLifecycleAndAllowance() {
        assertThat(ShipmentState.DRAFT.canTransitionTo(ShipmentState.PACKED)).isTrue();
        assertThat(ShipmentState.DRAFT.canTransitionTo(ShipmentState.SHIPPED)).isFalse();
        assertThat(ShipmentState.DRAFT.canTransitionTo(ShipmentState.DELIVERED)).isFalse();

        assertThat(ShipmentState.PACKED.canTransitionTo(ShipmentState.SHIPPED)).isTrue();
        assertThat(ShipmentState.PACKED.canTransitionTo(ShipmentState.DELIVERED))
                .isFalse();

        assertThat(ShipmentState.SHIPPED.canTransitionTo(ShipmentState.DELIVERED))
                .isTrue();
        assertThat(ShipmentState.SHIPPED.canTransitionTo(ShipmentState.RTO)).isTrue();
        assertThat(ShipmentState.DELIVERED.canTransitionTo(ShipmentState.SHIPPED))
                .isFalse();
        assertThat(ShipmentState.RETURNED_TO_ORIGIN.consumesOrderAllowance()).isFalse();
        assertThat(ShipmentState.DELIVERED.consumesOrderAllowance()).isTrue();
    }

    @Test
    void invoiceNumberAndDocumentKindNormalizeAndEnforceFormats() {
        assertThat(InvoiceNumber.normalizeFiscalSeries("fy26_retail", 2026)).isEqualTo("FY26_RETAIL");
        assertThat(InvoiceNumber.normalizeFiscalSeries("bad series!", 2026)).isEqualTo("2026");

        InvoiceNumber num = InvoiceNumber.formatInvoice("2026", 42L);
        assertThat(num.value()).isEqualTo("INV-2026-00042");
        assertThatThrownBy(() -> new InvoiceNumber("ORD-2026-00001")).isInstanceOf(IllegalArgumentException.class);

        assertThat(InvoiceDocumentKind.forInvoice(GstRegistrationType.REGULAR))
                .isEqualTo(InvoiceDocumentKind.TAX_INVOICE);
        assertThat(InvoiceDocumentKind.forInvoice(GstRegistrationType.UNREGISTERED))
                .isEqualTo(InvoiceDocumentKind.BILL_OF_SUPPLY);
        assertThat(InvoiceDocumentKind.forInvoice(GstRegistrationType.COMPOSITION))
                .isEqualTo(InvoiceDocumentKind.COMPOSITION_BILL_OF_SUPPLY);
    }

    @Test
    void invoiceAllocationPolicyReconcilesExactPaiseAcrossMultiPartialSplitsWithoutDuplicatingOrderFees() {
        UUID tenantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID jerseyAId = UUID.randomUUID();
        UUID jerseyBId = UUID.randomUUID();

        // Jersey A (qty 3, indivisible across 3 units with remainder on final split)
        OrderItem jerseyA = buildOrderItem(
                jerseyAId, tenantId, orderId, "JRSY-A-L", "India Home Jersey", 3, 333_333L, 500L, 19_970L, 19_970L);
        // Jersey B (qty 2)
        OrderItem jerseyB = buildOrderItem(
                jerseyBId, tenantId, orderId, "JRSY-B-M", "Away Kit Shorts", 2, 200_000L, 0L, 12_000L, 12_000L);

        long ancillaryTaxable = 13_000L; // shipping 10000 - shippingDiscount 2000 + codFee 5000
        long ancillaryCgst = 1_170L;
        long ancillarySgst = 1_170L;
        long orderSubtotal = jerseyA.lineSubtotalPaise() + jerseyB.lineSubtotalPaise();
        long orderDiscount = jerseyA.discountPaise() + jerseyB.discountPaise();
        long orderTaxable = jerseyA.taxablePaise() + jerseyB.taxablePaise() + ancillaryTaxable;
        long orderCgst = jerseyA.cgstPaise() + jerseyB.cgstPaise() + ancillaryCgst;
        long orderSgst = jerseyA.sgstPaise() + jerseyB.sgstPaise() + ancillarySgst;
        long orderTax = orderCgst + orderSgst;

        Order order = new Order(
                orderId,
                tenantId,
                new OrderNumber("ORD-2026-00017"),
                UUID.randomUUID(),
                null,
                null,
                null,
                UUID.randomUUID(),
                null,
                null,
                null,
                OrderPaymentMethod.COD,
                false,
                null,
                null,
                false,
                "{}",
                "{}",
                "{}",
                "INR",
                orderSubtotal,
                orderDiscount,
                10_000L,
                2_000L,
                5_000L,
                orderTaxable,
                orderCgst,
                orderSgst,
                0L,
                0L,
                orderTax,
                orderTaxable + orderTax,
                OrderStatus.CONFIRMED,
                false,
                null,
                null,
                NOW,
                null,
                null,
                null,
                1L,
                NOW,
                NOW);

        // Dispatch 1: partial Jersey A x2 (first invoice takes order-level ancillary shipping/COD ONCE)
        AllocatedInvoiceAmounts split1 = InvoiceAllocationPolicy.allocateForDispatch(
                order, List.of(jerseyA, jerseyB), List.of(), List.of(), Map.of(jerseyAId, 2));
        assertThat(split1.shippingPaise()).isEqualTo(10_000L);
        assertThat(split1.shippingDiscountPaise()).isEqualTo(2_000L);
        assertThat(split1.codFeePaise()).isEqualTo(5_000L);
        assertThat(split1.ancillaryTaxablePaise()).isEqualTo(13_000L);
        assertThat(split1.ancillaryCgstPaise()).isEqualTo(1_170L);

        UUID inv1Id = UUID.randomUUID();
        Invoice inv1 = toInvoice(inv1Id, tenantId, orderId, UUID.randomUUID(), "INV-2026-00001", split1);
        List<InvoiceItem> inv1Items = toInvoiceItems(tenantId, inv1Id, orderId, split1);

        // Dispatch 2: remainder Jersey A x1 + Jersey B x2 (must NOT duplicate shipping/COD fees)
        AllocatedInvoiceAmounts split2 = InvoiceAllocationPolicy.allocateForDispatch(
                order, List.of(jerseyA, jerseyB), List.of(inv1), inv1Items, Map.of(jerseyAId, 1, jerseyBId, 2));
        assertThat(split2.shippingPaise()).isZero();
        assertThat(split2.shippingDiscountPaise()).isZero();
        assertThat(split2.codFeePaise()).isZero();
        assertThat(split2.ancillaryTaxablePaise()).isZero();
        assertThat(split2.ancillaryCgstPaise()).isZero();

        // Exact paise-for-paise reconciliation across both partial invoices
        assertThat(split1.subtotalPaise() + split2.subtotalPaise()).isEqualTo(order.subtotalPaise());
        assertThat(split1.discountPaise() + split2.discountPaise()).isEqualTo(order.discountPaise());
        assertThat(split1.taxablePaise() + split2.taxablePaise()).isEqualTo(order.taxablePaise());
        assertThat(split1.cgstPaise() + split2.cgstPaise()).isEqualTo(order.cgstPaise());
        assertThat(split1.sgstPaise() + split2.sgstPaise()).isEqualTo(order.sgstPaise());
        assertThat(split1.taxPaise() + split2.taxPaise()).isEqualTo(order.taxPaise());
        assertThat(split1.grandTotalPaise() + split2.grandTotalPaise()).isEqualTo(order.grandTotalPaise());

        // Over-allocation after full invoicing must fail fast
        List<InvoiceItem> allPrior = new ArrayList<>(inv1Items);
        allPrior.addAll(toInvoiceItems(tenantId, UUID.randomUUID(), orderId, split2));
        assertThatThrownBy(() -> InvoiceAllocationPolicy.allocateForDispatch(
                        order, List.of(jerseyA, jerseyB), List.of(inv1), allPrior, Map.of(jerseyBId, 1)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void invoicePdfRendererGeneratesValidSinglePageAndMultiPageUnicodeDocumentsWithPdfBox() throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();
        InvoicePdfRenderer renderer = new InvoicePdfRenderer(mapper);

        String snapJson = buildSampleSnapshotJson(mapper, "29ABCDE1234F1Z5", "REGULAR", "INTRA_STATE");
        UUID tenantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID invId = UUID.randomUUID();

        // 1. Single-page TAX INVOICE with Unicode Rupee symbol and control-char sanitization
        Invoice singleInv = new Invoice(
                invId,
                tenantId,
                orderId,
                UUID.randomUUID(),
                InvoiceType.INVOICE,
                InvoiceDocumentKind.TAX_INVOICE,
                null,
                "2026",
                "INV-2026-00009",
                "INR",
                10_000L,
                1_000L,
                5_000L,
                0L,
                0L,
                14_000L,
                840L,
                840L,
                0L,
                0L,
                1_680L,
                15_680L,
                snapJson,
                "merchant-1",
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
        List<InvoiceItem> singleItems = List.of(new InvoiceItem(
                UUID.randomUUID(),
                tenantId,
                invId,
                orderId,
                UUID.randomUUID(),
                2,
                "KIT-M-01",
                "Match Jersey\nPro ₹ Edition",
                "61091000",
                "STANDARD",
                1200,
                10_000L,
                1_000L,
                9_000L,
                540L,
                540L,
                0L,
                0L,
                1_080L,
                10_080L,
                NOW));

        byte[] singlePdf = renderer.render(singleInv, singleItems);
        try (PDDocument doc = Loader.loadPDF(singlePdf)) {
            assertThat(doc.getNumberOfPages()).isEqualTo(1);
            assertThat(doc.getPage(0).getMediaBox().getWidth()).isEqualTo(PDRectangle.A4.getWidth());
            String text = new PDFTextStripper().getText(doc);
            assertThat(text).contains("TAX INVOICE");
            assertThat(text).contains("INV-2026-00009");
            assertThat(text).contains("29ABCDE1234F1Z5");
            assertThat(text).contains("KIT-M-01");
            assertThat(text).contains("156.80");
        }
    }

    @Test
    void invoicePdfRendererPaginatesLargeMultiPageOrdersWithoutClipping() throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();
        InvoicePdfRenderer renderer = new InvoicePdfRenderer(mapper);
        UUID tenantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID invId = UUID.randomUUID();

        // Large 65-item order must paginate cleanly across multiple A4 pages without clipping
        List<InvoiceItem> manyItems = new ArrayList<>(65);
        for (int i = 1; i <= 65; i++) {
            manyItems.add(new InvoiceItem(
                    UUID.randomUUID(),
                    tenantId,
                    invId,
                    orderId,
                    UUID.randomUUID(),
                    1,
                    "SKU-" + i,
                    "Fan Scarf Edition #" + i,
                    "6117",
                    "REDUCED",
                    500,
                    1_000L,
                    0L,
                    1_000L,
                    25L,
                    25L,
                    0L,
                    0L,
                    50L,
                    1_050L,
                    NOW));
        }
        String bosSnap = buildSampleSnapshotJson(mapper, null, "UNREGISTERED", "INTER_STATE");
        Invoice multiInv = new Invoice(
                UUID.randomUUID(),
                tenantId,
                orderId,
                UUID.randomUUID(),
                InvoiceType.INVOICE,
                InvoiceDocumentKind.BILL_OF_SUPPLY,
                null,
                "2026",
                "INV-2026-00010",
                "INR",
                65_000L,
                0L,
                0L,
                0L,
                0L,
                65_000L,
                0L,
                0L,
                0L,
                3_250L,
                3_250L,
                68_250L,
                bosSnap,
                "merchant-1",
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
        byte[] multiPdf = renderer.render(multiInv, manyItems);
        try (PDDocument multiDoc = Loader.loadPDF(multiPdf)) {
            assertThat(multiDoc.getNumberOfPages()).isGreaterThanOrEqualTo(2);
            String fullText = new PDFTextStripper().getText(multiDoc);
            assertThat(fullText).contains("BILL OF SUPPLY");
            assertThat(fullText).contains("(cont.)");
            assertThat(fullText).contains("SKU-1");
            assertThat(fullText).contains("SKU-65");
            assertThat(fullText).contains("682.50");
        }
    }

    private static OrderItem buildOrderItem(
            UUID id,
            UUID tenantId,
            UUID orderId,
            String sku,
            String title,
            int qty,
            long subtotal,
            long discount,
            long cgst,
            long sgst) {
        long taxable = subtotal - discount;
        long total = taxable + cgst + sgst;
        return new OrderItem(
                id,
                tenantId,
                orderId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "line-" + sku,
                sku.toLowerCase(),
                sku,
                title,
                "DEFAULT",
                "{}",
                "61091000",
                "STANDARD",
                null,
                null,
                1200,
                true,
                qty,
                qty,
                0,
                0,
                0,
                0,
                0,
                0,
                subtotal / qty,
                0L,
                subtotal / qty,
                0L,
                subtotal,
                discount,
                taxable,
                cgst,
                sgst,
                0L,
                0L,
                0L,
                total,
                false,
                NOW);
    }

    private static Invoice toInvoice(
            UUID id, UUID tenantId, UUID orderId, UUID shipmentId, String number, AllocatedInvoiceAmounts amt) {
        return new Invoice(
                id,
                tenantId,
                orderId,
                shipmentId,
                InvoiceType.INVOICE,
                InvoiceDocumentKind.TAX_INVOICE,
                null,
                "2026",
                number,
                "INR",
                amt.subtotalPaise(),
                amt.discountPaise(),
                amt.shippingPaise(),
                amt.shippingDiscountPaise(),
                amt.codFeePaise(),
                amt.taxablePaise(),
                amt.cgstPaise(),
                amt.sgstPaise(),
                amt.utgstPaise(),
                amt.igstPaise(),
                amt.taxPaise(),
                amt.grandTotalPaise(),
                "{}",
                "unit",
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

    private static List<InvoiceItem> toInvoiceItems(
            UUID tenantId, UUID invoiceId, UUID orderId, AllocatedInvoiceAmounts amt) {
        return amt.lines().stream()
                .map(line -> new InvoiceItem(
                        UUID.randomUUID(),
                        tenantId,
                        invoiceId,
                        orderId,
                        line.orderItem().id(),
                        line.quantity(),
                        line.orderItem().skuSnapshot(),
                        line.orderItem().titleSnapshot(),
                        line.orderItem().hsnCode(),
                        line.orderItem().taxClass(),
                        line.orderItem().gstRateBps(),
                        line.subtotalPaise(),
                        line.discountPaise(),
                        line.taxablePaise(),
                        line.cgstPaise(),
                        line.sgstPaise(),
                        line.utgstPaise(),
                        line.igstPaise(),
                        line.taxPaise(),
                        line.lineTotalPaise(),
                        NOW))
                .toList();
    }

    private static String buildSampleSnapshotJson(JsonMapper mapper, String gstin, String gstType, String supplyType) {
        Map<String, Object> seller = new LinkedHashMap<>();
        seller.put("legalName", "Kitroom Apparel Pvt Ltd");
        seller.put("gstRegistrationType", gstType);
        seller.put("gstin", gstin);
        seller.put("registeredStateCode", "KA");
        seller.put("originLocationCode", "WH-BLR");
        seller.put("originAddressLine1", "100 Feet Road");
        seller.put("originCity", "Bengaluru");
        seller.put("originStateCode", "KA");
        seller.put("originPostalCode", "560001");
        seller.put("originCountryCode", "IN");
        seller.put("supportEmail", "help@kitroom.test");
        Map<String, Object> party = Map.of(
                "recipientName", "Aarav Sharma",
                "phone", "9876543210",
                "line1", "12 MG Road",
                "city", "Bengaluru",
                "stateCode", "KA",
                "postalCode", "560001",
                "country", "IN");
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("orderDisplayNumber", "ORD-2026-00017");
        root.put("carrier", "BlueDart");
        root.put("trackingNumber", "BD123456");
        root.put("placeOfSupplyStateCode", "KA");
        root.put("supplyType", supplyType);
        root.put("seller", seller);
        root.put("billingAddress", party);
        root.put("shippingAddress", party);
        return mapper.writeValueAsString(root);
    }
}
