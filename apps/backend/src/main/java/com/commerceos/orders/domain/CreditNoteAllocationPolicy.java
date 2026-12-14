package com.commerceos.orders.domain;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure domain allocation policy computing GST-reconciled credit notes against one or more locked
 * original dispatch {@link Invoice}s. Preserves historical tax components, enforces cumulative
 * per-invoice and per-line limits, and splits multi-shipment refunds proportionally in exact paise.
 */
public final class CreditNoteAllocationPolicy {

    private CreditNoteAllocationPolicy() {}

    public record CreditNoteItemTarget(UUID orderItemId, int quantity, long amountPaise) {}

    public record CreditNoteAllocationRequest(
            long totalRefundAmountPaise,
            List<CreditNoteItemTarget> itemTargets,
            long shippingAmountPaise,
            long codFeeAmountPaise,
            long orderAdjustmentAmountPaise) {

        public CreditNoteAllocationRequest {
            itemTargets = itemTargets == null ? List.of() : List.copyOf(itemTargets);
        }
    }

    public record OriginalInvoiceCandidate(
            Invoice originalInvoice,
            List<InvoiceItem> originalItems,
            List<Invoice> priorCreditNotes,
            List<InvoiceItem> priorCreditNoteItems) {

        public OriginalInvoiceCandidate {
            Objects.requireNonNull(originalInvoice, "originalInvoice must not be null");
            originalItems = originalItems == null ? List.of() : List.copyOf(originalItems);
            priorCreditNotes = priorCreditNotes == null ? List.of() : List.copyOf(priorCreditNotes);
            priorCreditNoteItems = priorCreditNoteItems == null ? List.of() : List.copyOf(priorCreditNoteItems);
        }
    }

    public record AllocatedCreditNoteLine(
            InvoiceItem originalItem,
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

    public record AllocatedCreditNote(
            Invoice originalInvoice,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise,
            List<AllocatedCreditNoteLine> lines) {

        public AllocatedCreditNote {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    public record CreditNoteAllocationPlan(
            List<AllocatedCreditNote> allocations, long totalCreditedPaise, long unallocatedAmountPaise) {

        public CreditNoteAllocationPlan {
            allocations = allocations == null ? List.of() : List.copyOf(allocations);
        }
    }

    public static CreditNoteAllocationPlan allocate(
            List<OriginalInvoiceCandidate> candidates, CreditNoteAllocationRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        long requestedTotal = Math.max(0L, request.totalRefundAmountPaise());
        if (candidates == null || candidates.isEmpty() || requestedTotal == 0L) {
            return new CreditNoteAllocationPlan(List.of(), 0L, requestedTotal);
        }

        List<CandidateTracker> trackers = new ArrayList<>(candidates.size());
        for (OriginalInvoiceCandidate candidate : candidates) {
            trackers.add(CandidateTracker.fromCandidate(candidate));
        }

        long allocatedFromItems = allocateItemTargets(trackers, request.itemTargets());
        long allocatedShipping = allocateAncillaryFee(trackers, request.shippingAmountPaise(), true);
        long allocatedCod = allocateAncillaryFee(trackers, request.codFeeAmountPaise(), false);
        long alreadyAllocated = allocatedFromItems + allocatedShipping + allocatedCod;
        long remainingRequested = Math.max(0L, requestedTotal - alreadyAllocated);
        long adjustmentAllocated = allocateAdjustment(trackers, remainingRequested);

        long totalCredited = alreadyAllocated + adjustmentAllocated;
        List<AllocatedCreditNote> result = new ArrayList<>();
        for (CandidateTracker tracker : trackers) {
            if (tracker.allocGrandTotal > 0L) {
                result.add(tracker.toAllocatedCreditNote());
            }
        }
        return new CreditNoteAllocationPlan(result, totalCredited, Math.max(0L, requestedTotal - totalCredited));
    }

    private static long allocateItemTargets(List<CandidateTracker> trackers, List<CreditNoteItemTarget> itemTargets) {
        long allocatedSum = 0L;
        for (CreditNoteItemTarget target : itemTargets) {
            if (target.orderItemId() == null || target.amountPaise() <= 0L) {
                continue;
            }
            int remQty = Math.max(0, target.quantity());
            long remAmount = target.amountPaise();
            for (CandidateTracker tracker : trackers) {
                if (remAmount <= 0L) {
                    break;
                }
                long taken = allocateSingleItemCandidate(tracker, target.orderItemId(), remQty, remAmount);
                if (taken <= 0L) {
                    continue;
                }
                allocatedSum += taken;
                remAmount -= taken;
                ItemTracker item = tracker.itemsByOrderItemId.get(target.orderItemId());
                if (item != null && item.lastAllocatedQty > 0) {
                    remQty = Math.max(0, remQty - item.lastAllocatedQty);
                }
            }
        }
        return allocatedSum;
    }

    private static long allocateSingleItemCandidate(
            CandidateTracker tracker, UUID orderItemId, int remTargetQty, long remTargetAmount) {
        ItemTracker item = tracker.itemsByOrderItemId.get(orderItemId);
        if (item == null || item.remLineTotal <= 0L || tracker.remGrandTotal <= 0L) {
            return 0L;
        }
        long takeGross = Math.min(remTargetAmount, Math.min(item.remLineTotal, tracker.remGrandTotal));
        if (takeGross <= 0L) {
            return 0L;
        }
        if (item.remQty <= 0) {
            item.lastAllocatedQty = 0;
            return tracker.absorbAdjustmentOnly(takeGross);
        }
        int takeQty = remTargetQty > 0 ? Math.min(remTargetQty, item.remQty) : 1;
        SplitComponents split = splitLineAmount(tracker, item, takeGross);
        item.lastAllocatedQty = takeQty;
        item.consume(takeQty, split);
        tracker.recordItemLine(item.originalItem, takeQty, split);
        return split.gross;
    }

    private static long allocateAncillaryFee(List<CandidateTracker> trackers, long targetAmount, boolean shipping) {
        long rem = Math.max(0L, targetAmount);
        if (rem == 0L) {
            return 0L;
        }
        long allocated = 0L;
        for (CandidateTracker tracker : trackers) {
            if (rem <= 0L) {
                break;
            }
            if (tracker.remGrandTotal <= 0L) {
                continue;
            }
            long feeCap =
                    shipping ? Math.max(0L, tracker.remShipping - tracker.remShippingDiscount) : tracker.remCodFee;
            if (feeCap <= 0L) {
                continue;
            }
            long maxNonItem = Math.min(tracker.remGrandTotal, tracker.nonItemGrossRoom());
            long take = Math.min(rem, maxNonItem);
            if (take <= 0L) {
                continue;
            }
            SplitComponents split = splitHeaderRoom(tracker, take);
            long netComponentConsume = Math.min(feeCap, split.taxable);
            if (shipping) {
                long shipGross = Math.min(tracker.remShipping, netComponentConsume + tracker.remShippingDiscount);
                long shipDisc = Math.max(0L, Math.min(tracker.remShippingDiscount, shipGross - netComponentConsume));
                tracker.consumeShipping(shipGross, shipDisc, split);
            } else {
                tracker.consumeCodFee(netComponentConsume, split);
            }
            allocated += split.gross;
            rem -= split.gross;
        }
        return allocated;
    }

    private static long allocateAdjustment(List<CandidateTracker> trackers, long targetAmount) {
        long rem = Math.max(0L, targetAmount);
        if (rem == 0L) {
            return 0L;
        }
        long allocated = 0L;
        for (CandidateTracker tracker : trackers) {
            if (rem <= 0L) {
                break;
            }
            long taken = tracker.absorbAdjustmentOnly(rem);
            allocated += taken;
            rem -= taken;
        }
        return allocated;
    }

    private static SplitComponents splitLineAmount(CandidateTracker tracker, ItemTracker item, long requestedGross) {
        long gross = Math.min(requestedGross, Math.min(item.remLineTotal, tracker.remGrandTotal));
        long numTaxable = item.remTaxable;
        long numCgst = item.remCgst;
        long numSgst = item.remSgst;
        long numUtgst = item.remUtgst;
        long numIgst = item.remIgst;
        TaxBucket bucket = splitTaxableAndGst(
                gross,
                item.remLineTotal,
                numTaxable,
                numCgst,
                numSgst,
                numUtgst,
                numIgst,
                tracker.remTaxable,
                tracker.remCgst,
                tracker.remSgst,
                tracker.remUtgst,
                tracker.remIgst);
        long sub;
        long disc;
        if (gross == item.remLineTotal) {
            sub = Math.min(tracker.remSubtotal, item.remSubtotal);
            disc = Math.min(tracker.remDiscount, item.remDiscount);
        } else {
            sub = proportionalCap(gross, item.remLineTotal, item.remSubtotal, tracker.remSubtotal);
            disc = proportionalCap(gross, item.remLineTotal, item.remDiscount, tracker.remDiscount);
        }
        return new SplitComponents(
                gross, sub, disc, bucket.taxable, bucket.cgst, bucket.sgst, bucket.utgst, bucket.igst);
    }

    private static SplitComponents splitHeaderRoom(CandidateTracker tracker, long requestedGross) {
        long gross = Math.min(requestedGross, tracker.remGrandTotal);
        TaxBucket bucket = splitTaxableAndGst(
                gross,
                tracker.remGrandTotal,
                tracker.remTaxable,
                tracker.remCgst,
                tracker.remSgst,
                tracker.remUtgst,
                tracker.remIgst,
                tracker.remTaxable,
                tracker.remCgst,
                tracker.remSgst,
                tracker.remUtgst,
                tracker.remIgst);
        return new SplitComponents(gross, 0L, 0L, bucket.taxable, bucket.cgst, bucket.sgst, bucket.utgst, bucket.igst);
    }

    private static TaxBucket splitTaxableAndGst(
            long targetGross,
            long sourceGross,
            long srcTaxable,
            long srcCgst,
            long srcSgst,
            long srcUtgst,
            long srcIgst,
            long capTaxable,
            long capCgst,
            long capSgst,
            long capUtgst,
            long capIgst) {
        if (targetGross <= 0L) {
            return new TaxBucket(0L, 0L, 0L, 0L, 0L);
        }
        if (targetGross == sourceGross
                && srcTaxable <= capTaxable
                && srcCgst <= capCgst
                && srcSgst <= capSgst
                && srcUtgst <= capUtgst
                && srcIgst <= capIgst) {
            return new TaxBucket(srcTaxable, srcCgst, srcSgst, srcUtgst, srcIgst);
        }
        long[] weights = new long[] {srcTaxable, srcCgst, srcSgst, srcUtgst, srcIgst};
        long[] caps = new long[] {capTaxable, capCgst, capSgst, capUtgst, capIgst};
        long[] dist = distributeIntegerWeighted(targetGross, weights, caps);
        return new TaxBucket(dist[0], dist[1], dist[2], dist[3], dist[4]);
    }

    private static long[] distributeIntegerWeighted(long total, long[] weights, long[] caps) {
        int n = weights.length;
        long[] alloc = new long[n];
        long sumWeights = 0L;
        for (int i = 0; i < n; i++) {
            sumWeights += Math.max(0L, Math.min(weights[i], caps[i]));
        }
        if (sumWeights <= 0L) {
            return greedyFallbackFill(total, caps);
        }
        long assigned = 0L;
        for (int i = 0; i < n; i++) {
            long effectiveWeight = Math.max(0L, Math.min(weights[i], caps[i]));
            long share = (total * effectiveWeight) / sumWeights;
            long clamped = Math.min(share, caps[i]);
            alloc[i] = clamped;
            assigned += clamped;
        }
        long remainder = total - assigned;
        while (remainder > 0L) {
            int bestIdx = findBestRemainderIndex(alloc, caps, weights, total, sumWeights);
            if (bestIdx < 0) {
                break;
            }
            alloc[bestIdx]++;
            remainder--;
        }
        return alloc;
    }

    private static int findBestRemainderIndex(long[] alloc, long[] caps, long[] weights, long total, long sumWeights) {
        int bestIdx = -1;
        long bestDeficit = Long.MIN_VALUE;
        for (int i = 0; i < alloc.length; i++) {
            if (alloc[i] >= caps[i]) {
                continue;
            }
            long effectiveWeight = Math.max(0L, Math.min(weights[i], caps[i]));
            long deficit = (total * effectiveWeight) - (alloc[i] * sumWeights);
            if (deficit > bestDeficit) {
                bestDeficit = deficit;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static long[] greedyFallbackFill(long total, long[] caps) {
        long[] alloc = new long[caps.length];
        long rem = total;
        for (int i = 0; i < caps.length && rem > 0L; i++) {
            long take = Math.min(rem, Math.max(0L, caps[i]));
            alloc[i] = take;
            rem -= take;
        }
        return alloc;
    }

    private static long proportionalCap(long num, long denom, long sourceAmount, long capAmount) {
        if (num <= 0L || denom <= 0L || sourceAmount <= 0L || capAmount <= 0L) {
            return 0L;
        }
        if (num >= denom) {
            return Math.min(sourceAmount, capAmount);
        }
        return Math.min((sourceAmount * num) / denom, capAmount);
    }

    private record TaxBucket(long taxable, long cgst, long sgst, long utgst, long igst) {}

    private record SplitComponents(
            long gross, long subtotal, long discount, long taxable, long cgst, long sgst, long utgst, long igst) {

        long tax() {
            return cgst + sgst + utgst + igst;
        }
    }

    private static final class ItemTracker {
        private final InvoiceItem originalItem;
        private int remQty;
        private long remSubtotal;
        private long remDiscount;
        private long remTaxable;
        private long remCgst;
        private long remSgst;
        private long remUtgst;
        private long remIgst;
        private long remLineTotal;
        private int lastAllocatedQty;

        private ItemTracker(InvoiceItem originalItem) {
            this.originalItem = originalItem;
            this.remQty = originalItem.quantity();
            this.remSubtotal = originalItem.subtotalPaise();
            this.remDiscount = originalItem.discountPaise();
            this.remTaxable = originalItem.taxablePaise();
            this.remCgst = originalItem.cgstPaise();
            this.remSgst = originalItem.sgstPaise();
            this.remUtgst = originalItem.utgstPaise();
            this.remIgst = originalItem.igstPaise();
            this.remLineTotal = originalItem.lineTotalPaise();
        }

        private void subtractPrior(InvoiceItem cnItem) {
            this.remQty = Math.max(0, this.remQty - cnItem.quantity());
            this.remSubtotal = Math.max(0L, this.remSubtotal - cnItem.subtotalPaise());
            this.remDiscount = Math.max(0L, this.remDiscount - cnItem.discountPaise());
            this.remTaxable = Math.max(0L, this.remTaxable - cnItem.taxablePaise());
            this.remCgst = Math.max(0L, this.remCgst - cnItem.cgstPaise());
            this.remSgst = Math.max(0L, this.remSgst - cnItem.sgstPaise());
            this.remUtgst = Math.max(0L, this.remUtgst - cnItem.utgstPaise());
            this.remIgst = Math.max(0L, this.remIgst - cnItem.igstPaise());
            this.remLineTotal = Math.max(0L, this.remLineTotal - cnItem.lineTotalPaise());
        }

        private void consume(int qty, SplitComponents split) {
            this.remQty = Math.max(0, this.remQty - qty);
            this.remSubtotal = Math.max(0L, this.remSubtotal - split.subtotal);
            this.remDiscount = Math.max(0L, this.remDiscount - split.discount);
            this.remTaxable = Math.max(0L, this.remTaxable - split.taxable);
            this.remCgst = Math.max(0L, this.remCgst - split.cgst);
            this.remSgst = Math.max(0L, this.remSgst - split.sgst);
            this.remUtgst = Math.max(0L, this.remUtgst - split.utgst);
            this.remIgst = Math.max(0L, this.remIgst - split.igst);
            this.remLineTotal = Math.max(0L, this.remLineTotal - split.gross);
        }
    }

    private static final class CandidateTracker {
        private final Invoice originalInvoice;
        private final Map<UUID, ItemTracker> itemsByOrderItemId = new LinkedHashMap<>();
        private final Map<UUID, AllocatedCreditNoteLine> allocatedByOrderItemId = new LinkedHashMap<>();

        private long remSubtotal;
        private long remDiscount;
        private long remShipping;
        private long remShippingDiscount;
        private long remCodFee;
        private long remTaxable;
        private long remCgst;
        private long remSgst;
        private long remUtgst;
        private long remIgst;
        private long remGrandTotal;

        private long allocSubtotal;
        private long allocDiscount;
        private long allocShipping;
        private long allocShippingDiscount;
        private long allocCodFee;
        private long allocTaxable;
        private long allocCgst;
        private long allocSgst;
        private long allocUtgst;
        private long allocIgst;
        private long allocGrandTotal;

        private CandidateTracker(Invoice originalInvoice) {
            this.originalInvoice = originalInvoice;
            this.remSubtotal = originalInvoice.subtotalPaise();
            this.remDiscount = originalInvoice.discountPaise();
            this.remShipping = originalInvoice.shippingPaise();
            this.remShippingDiscount = originalInvoice.shippingDiscountPaise();
            this.remCodFee = originalInvoice.codFeePaise();
            this.remTaxable = originalInvoice.taxablePaise();
            this.remCgst = originalInvoice.cgstPaise();
            this.remSgst = originalInvoice.sgstPaise();
            this.remUtgst = originalInvoice.utgstPaise();
            this.remIgst = originalInvoice.igstPaise();
            this.remGrandTotal = originalInvoice.grandTotalPaise();
        }

        private static CandidateTracker fromCandidate(OriginalInvoiceCandidate candidate) {
            CandidateTracker tracker = new CandidateTracker(candidate.originalInvoice());
            for (InvoiceItem origItem : candidate.originalItems()) {
                tracker.itemsByOrderItemId.put(origItem.orderItemId(), new ItemTracker(origItem));
            }
            for (Invoice priorCn : candidate.priorCreditNotes()) {
                tracker.remSubtotal = Math.max(0L, tracker.remSubtotal - priorCn.subtotalPaise());
                tracker.remDiscount = Math.max(0L, tracker.remDiscount - priorCn.discountPaise());
                tracker.remShipping = Math.max(0L, tracker.remShipping - priorCn.shippingPaise());
                tracker.remShippingDiscount =
                        Math.max(0L, tracker.remShippingDiscount - priorCn.shippingDiscountPaise());
                tracker.remCodFee = Math.max(0L, tracker.remCodFee - priorCn.codFeePaise());
                tracker.remTaxable = Math.max(0L, tracker.remTaxable - priorCn.taxablePaise());
                tracker.remCgst = Math.max(0L, tracker.remCgst - priorCn.cgstPaise());
                tracker.remSgst = Math.max(0L, tracker.remSgst - priorCn.sgstPaise());
                tracker.remUtgst = Math.max(0L, tracker.remUtgst - priorCn.utgstPaise());
                tracker.remIgst = Math.max(0L, tracker.remIgst - priorCn.igstPaise());
                tracker.remGrandTotal = Math.max(0L, tracker.remGrandTotal - priorCn.grandTotalPaise());
            }
            for (InvoiceItem priorCnItem : candidate.priorCreditNoteItems()) {
                ItemTracker itemTracker = tracker.itemsByOrderItemId.get(priorCnItem.orderItemId());
                if (itemTracker != null) {
                    itemTracker.subtractPrior(priorCnItem);
                }
            }
            return tracker;
        }

        private long nonItemGrossRoom() {
            long itemRoom = 0L;
            for (ItemTracker item : itemsByOrderItemId.values()) {
                itemRoom += item.remLineTotal;
            }
            return Math.max(0L, remGrandTotal - itemRoom);
        }

        private void recordItemLine(InvoiceItem origItem, int qty, SplitComponents split) {
            AllocatedCreditNoteLine existing = allocatedByOrderItemId.get(origItem.orderItemId());
            if (existing == null) {
                allocatedByOrderItemId.put(
                        origItem.orderItemId(),
                        new AllocatedCreditNoteLine(
                                origItem,
                                qty,
                                split.subtotal,
                                split.discount,
                                split.taxable,
                                split.cgst,
                                split.sgst,
                                split.utgst,
                                split.igst,
                                split.tax(),
                                split.gross));
            } else {
                allocatedByOrderItemId.put(
                        origItem.orderItemId(),
                        new AllocatedCreditNoteLine(
                                origItem,
                                existing.quantity() + qty,
                                existing.subtotalPaise() + split.subtotal,
                                existing.discountPaise() + split.discount,
                                existing.taxablePaise() + split.taxable,
                                existing.cgstPaise() + split.cgst,
                                existing.sgstPaise() + split.sgst,
                                existing.utgstPaise() + split.utgst,
                                existing.igstPaise() + split.igst,
                                existing.taxPaise() + split.tax(),
                                existing.lineTotalPaise() + split.gross));
            }
            consumeHeaderTotals(split.subtotal, split.discount, split);
        }

        private void consumeShipping(long shipGross, long shipDiscount, SplitComponents split) {
            this.remShipping = Math.max(0L, this.remShipping - shipGross);
            this.remShippingDiscount = Math.max(0L, this.remShippingDiscount - shipDiscount);
            this.allocShipping += shipGross;
            this.allocShippingDiscount += shipDiscount;
            consumeHeaderTotals(0L, 0L, split);
        }

        private void consumeCodFee(long codAmount, SplitComponents split) {
            this.remCodFee = Math.max(0L, this.remCodFee - codAmount);
            this.allocCodFee += codAmount;
            consumeHeaderTotals(0L, 0L, split);
        }

        private long absorbAdjustmentOnly(long requested) {
            if (requested <= 0L || remGrandTotal <= 0L) {
                return 0L;
            }
            long take = Math.min(requested, remGrandTotal);
            SplitComponents split = splitHeaderRoom(this, take);
            long addSub = Math.min(remSubtotal, split.taxable);
            consumeHeaderTotals(addSub, 0L, split);
            return split.gross;
        }

        private void consumeHeaderTotals(long subtotalAdd, long discountAdd, SplitComponents split) {
            this.remSubtotal = Math.max(0L, this.remSubtotal - subtotalAdd);
            this.remDiscount = Math.max(0L, this.remDiscount - discountAdd);
            this.remTaxable = Math.max(0L, this.remTaxable - split.taxable);
            this.remCgst = Math.max(0L, this.remCgst - split.cgst);
            this.remSgst = Math.max(0L, this.remSgst - split.sgst);
            this.remUtgst = Math.max(0L, this.remUtgst - split.utgst);
            this.remIgst = Math.max(0L, this.remIgst - split.igst);
            this.remGrandTotal = Math.max(0L, this.remGrandTotal - split.gross);

            this.allocSubtotal += subtotalAdd;
            this.allocDiscount += discountAdd;
            this.allocTaxable += split.taxable;
            this.allocCgst += split.cgst;
            this.allocSgst += split.sgst;
            this.allocUtgst += split.utgst;
            this.allocIgst += split.igst;
            this.allocGrandTotal += split.gross;
        }

        private AllocatedCreditNote toAllocatedCreditNote() {
            long allocTax = allocCgst + allocSgst + allocUtgst + allocIgst;
            return new AllocatedCreditNote(
                    originalInvoice,
                    allocSubtotal,
                    allocDiscount,
                    allocShipping,
                    allocShippingDiscount,
                    allocCodFee,
                    allocTaxable,
                    allocCgst,
                    allocSgst,
                    allocUtgst,
                    allocIgst,
                    allocTax,
                    allocGrandTotal,
                    List.copyOf(allocatedByOrderItemId.values()));
        }
    }
}
