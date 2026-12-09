package com.commerceos.orders.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Deterministic exact-paise invoice allocation helper across full and partial shipment dispatches.
 *
 * <p>Each line item allocates exact proportional shares using remaining billable balances from the
 * immutable {@link OrderItem} minus prior issued {@link InvoiceItem} rows, assigning exact remainder
 * on the final dispatch of each line. Order-level delivery charges (shipping, shipping discount,
 * COD fee, and ancillary shipping/COD GST) are billed once on the first dispatched invoice and never
 * duplicated on subsequent partial dispatches.
 */
public final class InvoiceAllocationPolicy {

    private InvoiceAllocationPolicy() {}

    public record AllocatedInvoiceAmounts(
            List<AllocatedLineAmounts> lines,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long ancillaryTaxablePaise,
            long ancillaryCgstPaise,
            long ancillarySgstPaise,
            long ancillaryUtgstPaise,
            long ancillaryIgstPaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise) {}

    public record AllocatedLineAmounts(
            OrderItem orderItem,
            int quantity,
            long subtotalPaise,
            long discountPaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long lineTotalPaise) {}

    private record AncillaryTotals(
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise) {

        private static final AncillaryTotals ZERO = new AncillaryTotals(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
    }

    public static AllocatedInvoiceAmounts allocateForDispatch(
            Order order,
            List<OrderItem> allOrderItems,
            List<Invoice> priorInvoices,
            List<InvoiceItem> priorInvoiceItems,
            Map<UUID, Integer> dispatchQtyByOrderItemId) {
        Objects.requireNonNull(order, "order must not be null");
        Objects.requireNonNull(allOrderItems, "allOrderItems must not be null");
        Objects.requireNonNull(priorInvoices, "priorInvoices must not be null");
        Objects.requireNonNull(priorInvoiceItems, "priorInvoiceItems must not be null");
        Objects.requireNonNull(dispatchQtyByOrderItemId, "dispatchQtyByOrderItemId must not be null");

        Map<UUID, PriorTotals> priorByItemId = summarizePriorItems(priorInvoiceItems);
        List<OrderItem> sortedItems = selectSortedDispatchItems(allOrderItems, dispatchQtyByOrderItemId);

        List<AllocatedLineAmounts> lines = new ArrayList<>(sortedItems.size());
        long sumSubtotal = 0L;
        long sumDiscount = 0L;
        long sumLineTaxable = 0L;
        long sumLineCgst = 0L;
        long sumLineSgst = 0L;
        long sumLineUtgst = 0L;
        long sumLineIgst = 0L;

        for (OrderItem oi : sortedItems) {
            AllocatedLineAmounts line = allocateSingleLine(
                    oi, dispatchQtyByOrderItemId.get(oi.id()), priorByItemId.getOrDefault(oi.id(), PriorTotals.ZERO));
            lines.add(line);
            sumSubtotal += line.subtotalPaise();
            sumDiscount += line.discountPaise();
            sumLineTaxable += line.taxablePaise();
            sumLineCgst += line.cgstPaise();
            sumLineSgst += line.sgstPaise();
            sumLineUtgst += line.utgstPaise();
            sumLineIgst += line.igstPaise();
        }

        // Order-level shipping, shipping discount, COD fee, and ancillary shipping/COD taxes
        // are billed once on the first dispatched invoice and never duplicated across split shipments.
        AncillaryTotals ancillary =
                priorInvoices.isEmpty() ? computeAncillaryTotals(order, allOrderItems) : AncillaryTotals.ZERO;

        long taxablePaise = sumLineTaxable + ancillary.taxablePaise();
        long cgstPaise = sumLineCgst + ancillary.cgstPaise();
        long sgstPaise = sumLineSgst + ancillary.sgstPaise();
        long utgstPaise = sumLineUtgst + ancillary.utgstPaise();
        long igstPaise = sumLineIgst + ancillary.igstPaise();
        long taxPaise = cgstPaise + sgstPaise + utgstPaise + igstPaise;
        long grandTotalPaise = taxablePaise + taxPaise;

        return new AllocatedInvoiceAmounts(
                List.copyOf(lines),
                sumSubtotal,
                sumDiscount,
                ancillary.shippingPaise(),
                ancillary.shippingDiscountPaise(),
                ancillary.codFeePaise(),
                ancillary.taxablePaise(),
                ancillary.cgstPaise(),
                ancillary.sgstPaise(),
                ancillary.utgstPaise(),
                ancillary.igstPaise(),
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise);
    }

    private static Map<UUID, PriorTotals> summarizePriorItems(List<InvoiceItem> priorInvoiceItems) {
        Map<UUID, PriorTotals> priorByItemId = new LinkedHashMap<>();
        for (InvoiceItem item : priorInvoiceItems) {
            priorByItemId.merge(item.orderItemId(), PriorTotals.from(item), PriorTotals::add);
        }
        return priorByItemId;
    }

    private static List<OrderItem> selectSortedDispatchItems(
            List<OrderItem> allOrderItems, Map<UUID, Integer> dispatchQtyByOrderItemId) {
        List<OrderItem> sortedItems = allOrderItems.stream()
                .filter(i -> dispatchQtyByOrderItemId.getOrDefault(i.id(), 0) > 0)
                .sorted(Comparator.comparing(OrderItem::id))
                .toList();
        if (sortedItems.isEmpty()) {
            throw new IllegalArgumentException("At least one positive dispatch quantity is required");
        }
        return sortedItems;
    }

    private static AllocatedLineAmounts allocateSingleLine(OrderItem oi, int qty, PriorTotals prior) {
        int remainingQty = (oi.orderedQty() - oi.cancelledQty()) - prior.qty();
        if (remainingQty <= 0 || qty > remainingQty) {
            throw new IllegalStateException("Dispatch quantity exceeds remaining invoiceable quantity for " + oi.id());
        }
        long lineSub = allocateComponent(oi.lineSubtotalPaise() - prior.subtotal(), qty, remainingQty);
        long rawDisc = allocateComponent(oi.discountPaise() - prior.discount(), qty, remainingQty);
        long lineDisc = Math.min(lineSub, rawDisc);
        long lineTaxable = allocateComponent(oi.taxablePaise() - prior.taxable(), qty, remainingQty);
        long lineCgst = allocateComponent(oi.cgstPaise() - prior.cgst(), qty, remainingQty);
        long lineSgst = allocateComponent(oi.sgstPaise() - prior.sgst(), qty, remainingQty);
        long lineUtgst = allocateComponent(oi.utgstPaise() - prior.utgst(), qty, remainingQty);
        long lineIgst = allocateComponent(oi.igstPaise() - prior.igst(), qty, remainingQty);
        long lineTax = lineCgst + lineSgst + lineUtgst + lineIgst;
        return new AllocatedLineAmounts(
                oi,
                qty,
                lineSub,
                lineDisc,
                lineTaxable,
                lineCgst,
                lineSgst,
                lineUtgst,
                lineIgst,
                lineTax,
                lineTaxable + lineTax);
    }

    private static long allocateComponent(long remainingRaw, int qty, int remainingQty) {
        long remaining = Math.max(0L, remainingRaw);
        return qty == remainingQty ? remaining : proRate(remaining, qty, remainingQty);
    }

    private static AncillaryTotals computeAncillaryTotals(Order order, List<OrderItem> allOrderItems) {
        long allItemsTaxable =
                allOrderItems.stream().mapToLong(OrderItem::taxablePaise).sum();
        long allItemsCgst =
                allOrderItems.stream().mapToLong(OrderItem::cgstPaise).sum();
        long allItemsSgst =
                allOrderItems.stream().mapToLong(OrderItem::sgstPaise).sum();
        long allItemsUtgst =
                allOrderItems.stream().mapToLong(OrderItem::utgstPaise).sum();
        long allItemsIgst =
                allOrderItems.stream().mapToLong(OrderItem::igstPaise).sum();

        return new AncillaryTotals(
                order.shippingPaise(),
                order.shippingDiscountPaise(),
                order.codFeePaise(),
                Math.max(0L, order.taxablePaise() - allItemsTaxable),
                Math.max(0L, order.cgstPaise() - allItemsCgst),
                Math.max(0L, order.sgstPaise() - allItemsSgst),
                Math.max(0L, order.utgstPaise() - allItemsUtgst),
                Math.max(0L, order.igstPaise() - allItemsIgst));
    }

    private static long proRate(long remainingPaise, int qty, int remainingQty) {
        if (remainingPaise == 0L || qty == 0) {
            return 0L;
        }
        return BigDecimal.valueOf(remainingPaise)
                .multiply(BigDecimal.valueOf(qty))
                .divide(BigDecimal.valueOf(remainingQty), 0, RoundingMode.HALF_UP)
                .longValueExact();
    }

    private record PriorTotals(
            int qty, long subtotal, long discount, long taxable, long cgst, long sgst, long utgst, long igst) {

        private static final PriorTotals ZERO = new PriorTotals(0, 0L, 0L, 0L, 0L, 0L, 0L, 0L);

        private static PriorTotals from(InvoiceItem item) {
            return new PriorTotals(
                    item.quantity(),
                    item.subtotalPaise(),
                    item.discountPaise(),
                    item.taxablePaise(),
                    item.cgstPaise(),
                    item.sgstPaise(),
                    item.utgstPaise(),
                    item.igstPaise());
        }

        private PriorTotals add(PriorTotals other) {
            return new PriorTotals(
                    qty + other.qty,
                    subtotal + other.subtotal,
                    discount + other.discount,
                    taxable + other.taxable,
                    cgst + other.cgst,
                    sgst + other.sgst,
                    utgst + other.utgst,
                    igst + other.igst);
        }
    }
}
