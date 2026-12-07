package com.commerceos.checkout.internal.privacy;

import com.commerceos.checkout.domain.CheckoutQuote;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteAddressSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLineSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteStatus;
import com.commerceos.checkout.internal.persistence.CartJdbcRepository;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteIntegrityCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteJdbcRepository;
import com.commerceos.customers.application.CustomerPrivacyParticipant;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Propagates DPDP personal data export, erasure, and mandatory invalidation across persisted
 * {@code public.checkout_quotes}, including guest-origin quotes whose carts were verified-merged into
 * the customer's account carts, while strictly honoring {@code customers -> carts -> checkout_quotes}
 * {@code FOR UPDATE} lock order and V036 least-privilege {@code UPDATE}-only erasure without
 * re-signing erased hashes.
 */
@Component
@Order(10)
public class QuoteCustomerPrivacyParticipant implements CustomerPrivacyParticipant {

    private static final String EXPORT_MODULE = "checkout_quotes";

    private final CartJdbcRepository cartRepository;
    private final CheckoutQuoteJdbcRepository quoteRepository;
    private final CheckoutQuoteIntegrityCodec integrityCodec;
    private final CheckoutCursorCodec cursorCodec;
    private final TenantTransactionExecutor tenantTxExecutor;

    public QuoteCustomerPrivacyParticipant(
            CartJdbcRepository cartRepository,
            CheckoutQuoteJdbcRepository quoteRepository,
            CheckoutQuoteIntegrityCodec integrityCodec,
            CheckoutCursorCodec cursorCodec,
            TenantTransactionExecutor tenantTxExecutor) {
        this.cartRepository = Objects.requireNonNull(cartRepository, "cartRepository must not be null");
        this.quoteRepository = Objects.requireNonNull(quoteRepository, "quoteRepository must not be null");
        this.integrityCodec = Objects.requireNonNull(integrityCodec, "integrityCodec must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    @Override
    public String participantName() {
        return EXPORT_MODULE;
    }

    @Override
    public PropagationOutcome onCustomerAnonymized(
            UUID tenantId, UUID customerId, UUID shopperIdentityId, Instant occurredAt) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        Instant effectiveTime = occurredAt != null ? occurredAt : quoteRepository.dbClockNow(tenantId);
        // Lock order: customers (already FOR UPDATE in PrivacyRequestService) -> carts -> checkout_quotes
        List<UUID> linkedCartIds = cartRepository.lockCustomerAndMergedCartIdsForUpdate(tenantId, customerId);
        List<CheckoutQuote> lockedQuotes = quoteRepository.lockForPrivacyErasure(tenantId, customerId, linkedCartIds);

        int anonymizedQuotes = 0;
        for (CheckoutQuote quote : lockedQuotes) {
            String erasedOwnerHash = cursorCodec.hmacHex("quote-anon|" + tenantId + "|" + quote.id());
            String sanitizedComponents =
                    integrityCodec.scrubComponentsForAnonymization(quote.componentsJson(), quote.id());
            anonymizedQuotes += quoteRepository.anonymizeQuote(
                    tenantId,
                    quote.id(),
                    erasedOwnerHash,
                    sanitizedComponents,
                    CheckoutQuoteIntegrityCodec.ERASED_ADDRESS_JSON,
                    effectiveTime);
        }

        String detail = "lockedCarts=" + linkedCartIds.size() + ",anonymizedQuotes=" + anonymizedQuotes;
        return new PropagationOutcome(EXPORT_MODULE, PropagationStatus.COMPLETED, detail);
    }

    @Override
    public Optional<PrivacyParticipantExportSection> exportCustomerData(UUID tenantId, UUID customerId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        Instant dbNow = quoteRepository.dbClockNow(tenantId);
        List<UUID> linkedCartIds = cartRepository.findCustomerAndMergedCartIds(tenantId, customerId);
        List<CheckoutQuote> quotes = quoteRepository.findForPrivacyExport(tenantId, customerId, linkedCartIds);
        if (quotes.isEmpty()) {
            return Optional.of(new PrivacyParticipantExportSection(EXPORT_MODULE, List.of()));
        }

        List<Map<String, Object>> exported = new ArrayList<>(quotes.size());
        for (CheckoutQuote quote : quotes) {
            integrityCodec
                    .tryDeserializeUnverifiedForExport(quote)
                    .ifPresent(snapshot -> exported.add(toExportRecord(quote, snapshot, dbNow)));
        }
        return Optional.of(new PrivacyParticipantExportSection(EXPORT_MODULE, exported));
    }

    private static Map<String, Object> toExportRecord(
            CheckoutQuote quote, CheckoutQuoteSnapshot snapshot, Instant dbNow) {
        CheckoutQuoteStatus effectiveStatus =
                (quote.status() == CheckoutQuoteStatus.ACTIVE && !dbNow.isBefore(quote.expiresAt()))
                        ? CheckoutQuoteStatus.EXPIRED
                        : quote.status();

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("quoteId", quote.id().toString());
        record.put("cartId", quote.cartId().toString());
        record.put("cartVersion", quote.cartVersion());
        record.put("ownershipType", snapshot.identity().ownershipType().name());
        record.put("status", effectiveStatus.name());
        record.put("currency", snapshot.taxContext().currency());
        record.put("paymentMethod", snapshot.payment().paymentMethod().name());
        record.put("createdAt", quote.createdAt().toString());
        record.put("expiresAt", quote.expiresAt().toString());
        if (quote.invalidatedAt() != null) {
            record.put("invalidatedAt", quote.invalidatedAt().toString());
        }
        record.put("deliveryAddress", toExportAddress(snapshot.deliveryAddress()));
        record.put(
                "items",
                snapshot.lines().stream()
                        .map(QuoteCustomerPrivacyParticipant::toExportLine)
                        .toList());
        if (snapshot.coupon() != null) {
            Map<String, Object> couponMap = new LinkedHashMap<>();
            couponMap.put("couponId", snapshot.coupon().couponId().toString());
            couponMap.put("normalizedCode", snapshot.coupon().normalizedCode());
            couponMap.put("discountType", snapshot.coupon().discountType().name());
            couponMap.put("merchandiseDiscountPaise", snapshot.coupon().merchandiseDiscountPaise());
            couponMap.put("freeShippingBenefit", snapshot.coupon().freeShippingBenefit());
            record.put("coupon", couponMap);
        }
        record.put("totals", toExportTotals(snapshot));
        return record;
    }

    private static Map<String, Object> toExportAddress(QuoteAddressSnapshot addr) {
        Map<String, Object> addressMap = new LinkedHashMap<>();
        if (addr.addressId() != null) {
            addressMap.put("addressId", addr.addressId().toString());
        }
        addressMap.put("recipientName", addr.recipientName());
        addressMap.put("phone", addr.phone());
        addressMap.put("line1", addr.line1());
        if (addr.line2() != null) {
            addressMap.put("line2", addr.line2());
        }
        addressMap.put("city", addr.city());
        addressMap.put("stateCode", addr.stateCode());
        addressMap.put("postalCode", addr.postalCode());
        addressMap.put("country", addr.country());
        return addressMap;
    }

    private static Map<String, Object> toExportLine(QuoteLineSnapshot line) {
        List<Map<String, Object>> addons = line.addons().stream()
                .map(a -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("addonId", a.addonId().toString());
                    m.put("code", a.code());
                    m.put("type", a.type().name());
                    m.put("label", a.label());
                    m.put("value", a.normalizedValue());
                    m.put("unitPricePaise", a.unitPricePaise());
                    return m;
                })
                .toList();
        Map<String, Object> lineMap = new LinkedHashMap<>();
        lineMap.put("lineId", line.lineId());
        lineMap.put("productId", line.productId().toString());
        lineMap.put("productTitle", line.productTitle());
        lineMap.put("variantId", line.variantId().toString());
        lineMap.put("sku", line.sku());
        lineMap.put("optionSignature", line.optionSignature());
        lineMap.put("quantity", line.quantity());
        lineMap.put("configuredUnitPricePaise", line.configuredUnitPricePaise());
        lineMap.put("finalLinePayablePaise", line.finalLinePayablePaise());
        lineMap.put("addons", addons);
        return lineMap;
    }

    private static Map<String, Object> toExportTotals(CheckoutQuoteSnapshot s) {
        var t = s.totals();
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("merchandiseSubtotalPaise", t.configuredMerchandiseSubtotalPaise());
        totals.put("merchandiseDiscountPaise", t.totalMerchandiseDiscountPaise());
        totals.put("merchandisePayablePaise", t.merchandisePayablePaise());
        totals.put("shippingBeforeDiscountPaise", s.shipping().shippingBeforeDiscountPaise());
        totals.put("shippingDiscountPaise", s.shipping().shippingDiscountPaise());
        totals.put("shippingPayablePaise", t.shippingPayablePaise());
        totals.put("codFeePaise", s.payment().codFeePaise());
        totals.put("codPayablePaise", t.codPayablePaise());
        totals.put("aggregateTaxablePaise", t.aggregateTaxablePaise());
        totals.put("cgstPaise", t.cgstPaise());
        totals.put("sgstPaise", t.sgstPaise());
        totals.put("utgstPaise", t.utgstPaise());
        totals.put("igstPaise", t.igstPaise());
        totals.put("totalGstPaise", t.totalGstPaise());
        totals.put("grandTotalPaise", t.grandTotalPaise());
        return totals;
    }
}
