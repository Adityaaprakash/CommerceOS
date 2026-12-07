package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.domain.CheckoutQuote;
import com.commerceos.checkout.domain.CheckoutQuoteCanonicalizer;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.OwnershipType;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteAddonSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteAddressSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteCouponConditionsSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteCouponSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteIdentity;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLifecycleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLineSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteOriginSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePaymentMethod;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePaymentSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePromotionRuleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteShippingSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxBreakdown;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxContextSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxRuleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTotalsSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteWeightSlabSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteStatus;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.StateTaxComponentType;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.SupplyType;
import com.commerceos.checkout.domain.PricingDomainModels.TaxTreatment;
import com.commerceos.checkout.domain.PromotionRuleType;
import com.commerceos.checkout.domain.ShippingRatePolicy.Method;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteIntegrityCodec;
import com.commerceos.shared.web.KeysetCursorCodec;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class CheckoutQuoteSnapshotAndHmacUnitTests {

    private static final byte[] TEST_SIGNING_KEY =
            "test-only-synthetic-checkout-quote-key-32b".getBytes(StandardCharsets.UTF_8);

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final CheckoutQuoteIntegrityCodec codec = new CheckoutQuoteIntegrityCodec(TEST_SIGNING_KEY, jsonMapper);

    @Test
    void deterministicSignaturesAndJsonRoundTripPreserveLeadingZeroPersonalization() {
        CheckoutQuoteSnapshot snap = baselineSnapshot();
        String sig1 = codec.sign(snap);
        String sig2 = codec.sign(baselineSnapshotWithIdenticalIds(snap));

        assertThat(sig1).hasSize(64).matches("^[0-9a-f]{64}$");
        assertThat(sig2).isEqualTo(sig1);
        assertThat(codec.verify(snap, sig1)).isTrue();

        CheckoutQuote persisted = toPersistedQuote(snap, sig1);
        CheckoutQuoteSnapshot reconstructed = codec.deserializeAndVerifyConsistency(persisted);

        assertThat(reconstructed).isEqualTo(snap);
        assertThat(reconstructed.lines().getFirst().addons().get(1).normalizedValue())
                .isEqualTo("00");
        assertThat(reconstructed.lines().get(1).addons().getFirst().normalizedValue())
                .isEqualTo("07");
        assertThat(codec.sign(reconstructed)).isEqualTo(sig1);
    }

    @Test
    void nonSemanticCollectionReorderingProducesIdenticalSignature() {
        CheckoutQuoteSnapshot base = baselineSnapshot();
        String baseSig = codec.sign(base);

        QuoteLineSnapshot line0 = base.lines().get(0);
        QuoteLineSnapshot line1 = base.lines().get(1);
        QuoteLineSnapshot line0ReversedAddons = new QuoteLineSnapshot(
                line0.lineId(),
                line0.productId(),
                line0.productSlug(),
                line0.variantId(),
                line0.sku(),
                line0.productTitle(),
                line0.optionSignature(),
                line0.configurationHash(),
                line0.quantity(),
                line0.baseUnitPricePaise(),
                List.of(line0.addons().get(1), line0.addons().get(0)),
                line0.addonUnitTotalPaise(),
                line0.configuredUnitPricePaise(),
                line0.extendedLineAmountPaise(),
                line0.lineDiscountPaise(),
                line0.allocatedOrderDiscountPaise(),
                line0.totalDiscountPaise(),
                line0.taxableAmountPaise(),
                line0.taxClass(),
                line0.hsnCode(),
                line0.appliedTaxRule(),
                line0.taxBreakdown(),
                line0.finalLinePayablePaise(),
                line0.codAllowed());

        QuoteShippingSnapshot shipReversedSlabs = new QuoteShippingSnapshot(
                base.shipping().shippingZoneId(),
                base.shipping().shippingZoneVersion(),
                base.shipping().method(),
                base.shipping().flatChargePaise(),
                List.of(base.shipping().slabs().get(1), base.shipping().slabs().get(0)),
                base.shipping().freeShippingThresholdPaise(),
                base.shipping().thresholdReached(),
                base.shipping().shipmentWeightGrams(),
                base.shipping().selectedSlab(),
                base.shipping().shippingBeforeDiscountPaise(),
                base.shipping().shippingDiscountPaise(),
                base.shipping().netShippingPaise(),
                base.shipping().shippingTaxablePaise(),
                base.shipping().shippingTaxBreakdown(),
                base.shipping().shippingPayablePaise(),
                base.shipping().configuredShippingTaxRuleId(),
                base.shipping().appliedShippingTaxRule());

        QuoteCouponConditionsSnapshot cond = base.coupon().eligibilityConditions();
        QuoteCouponSnapshot couponReversed = new QuoteCouponSnapshot(
                base.coupon().couponId(),
                base.coupon().normalizedCode(),
                base.coupon().couponVersion(),
                base.coupon().discountType(),
                base.coupon().eligibleBasisPaise(),
                base.coupon().merchandiseDiscountPaise(),
                base.coupon().freeShippingBenefit(),
                List.of(
                        base.coupon().eligibleLineIds().get(1),
                        base.coupon().eligibleLineIds().get(0)),
                base.coupon().excludedLineIds(),
                new QuoteCouponConditionsSnapshot(
                        cond.discountAmountPaise(),
                        cond.discountRateBps(),
                        cond.maxDiscountPaise(),
                        cond.minSubtotalPaise(),
                        cond.validFrom(),
                        cond.validUntil(),
                        cond.usageCap(),
                        cond.perCustomerCap(),
                        cond.appliesToAll(),
                        cond.verifiedCustomerRequired(),
                        List.of(
                                cond.promotionRules().get(1),
                                cond.promotionRules().get(0))));

        CheckoutQuoteSnapshot reordered = new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                List.of(line1, line0ReversedAddons),
                base.deliveryAddress(),
                base.stockOrigin(),
                shipReversedSlabs,
                couponReversed,
                base.payment(),
                base.taxContext(),
                base.totals(),
                base.lifecycle());

        assertThat(codec.sign(reordered)).isEqualTo(baseSig);
    }

    @Test
    void domainSeparationPreventsCursorCodecInterchangeabilityAndRejectsInvalidSignatures() {
        CheckoutQuoteSnapshot base = baselineSnapshot();
        String sig = codec.sign(base);

        KeysetCursorCodec cursorCodec = new KeysetCursorCodec(TEST_SIGNING_KEY);
        String cursorDigest = cursorCodec.hmacSha256Hex(
                new String(CheckoutQuoteCanonicalizer.canonicalize(base), StandardCharsets.UTF_8));
        assertThat(cursorDigest).isNotEqualTo(sig);
        assertThat(codec.verify(base, cursorDigest)).isFalse();

        String tamperedHex = (sig.charAt(0) == 'a' ? "b" : "a") + sig.substring(1);
        assertThat(codec.verify(base, tamperedHex)).isFalse();
        assertThat(codec.verify(base, "not-hex")).isFalse();

        CheckoutQuoteIntegrityCodec rotatedCodec = new CheckoutQuoteIntegrityCodec(
                "different-synthetic-key-32-bytes-abcd".getBytes(StandardCharsets.UTF_8), jsonMapper);
        assertThat(rotatedCodec.verify(base, sig)).isFalse();

        String b64 = Base64.getEncoder().encodeToString(TEST_SIGNING_KEY);
        assertThat(KeysetCursorCodec.decodeAndValidateKey(b64, "test.key")).isEqualTo(TEST_SIGNING_KEY);
    }

    @Test
    void materialTamperingAcrossEverySectionInvalidatesSignatureOrConsistency() {
        CheckoutQuoteSnapshot base = baselineSnapshot();
        String validSig = codec.sign(base);

        // 1. Monetary tampering on totals & line payable (consistently shifted so snapshot builds, then HMAC fails)
        QuoteLineSnapshot baseLine0 = base.lines().get(0);
        QuoteLineSnapshot shiftedLine0 = new QuoteLineSnapshot(
                baseLine0.lineId(),
                baseLine0.productId(),
                baseLine0.productSlug(),
                baseLine0.variantId(),
                baseLine0.sku(),
                baseLine0.productTitle(),
                baseLine0.optionSignature(),
                baseLine0.configurationHash(),
                baseLine0.quantity(),
                baseLine0.baseUnitPricePaise(),
                baseLine0.addons(),
                baseLine0.addonUnitTotalPaise(),
                baseLine0.configuredUnitPricePaise(),
                baseLine0.extendedLineAmountPaise(),
                baseLine0.lineDiscountPaise(),
                baseLine0.allocatedOrderDiscountPaise(),
                baseLine0.totalDiscountPaise(),
                baseLine0.taxableAmountPaise() - 100L,
                baseLine0.taxClass(),
                baseLine0.hsnCode(),
                baseLine0.appliedTaxRule(),
                baseLine0.taxBreakdown(),
                baseLine0.finalLinePayablePaise() - 100L,
                baseLine0.codAllowed());
        CheckoutQuoteSnapshot alteredTotal = new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                List.of(shiftedLine0, base.lines().get(1)),
                base.deliveryAddress(),
                base.stockOrigin(),
                base.shipping(),
                base.coupon(),
                base.payment(),
                base.taxContext(),
                withTotalsGrand(base.totals(), base.totals().grandTotalPaise() - 100L),
                base.lifecycle());
        assertThat(codec.verify(alteredTotal, validSig)).isFalse();
        assertThatThrownBy(() -> codec.deserializeAndVerifyConsistency(new CheckoutQuote(
                        base.identity().quoteId(),
                        base.identity().tenantId(),
                        base.identity().cartId(),
                        base.identity().cartVersion(),
                        base.identity().customerId(),
                        base.identity().guestCartTokenHash(),
                        base.coupon().couponId(),
                        base.shipping().shippingZoneId(),
                        base.taxContext().currency(),
                        codec.serializeComponents(base),
                        base.payment().codFeePaise(),
                        base.totals().grandTotalPaise() - 100L,
                        codec.serializeAddress(base.deliveryAddress()),
                        base.taxContext().taxPolicyVersion(),
                        base.lifecycle().expiresAt(),
                        validSig,
                        CheckoutQuoteStatus.ACTIVE,
                        base.lifecycle().createdAt(),
                        null)))
                .isInstanceOf(IllegalStateException.class);

        // 2. Quantity tampering
        QuoteLineSnapshot l0 = base.lines().get(0);
        QuoteLineSnapshot alteredQtyLine = new QuoteLineSnapshot(
                l0.lineId(),
                l0.productId(),
                l0.productSlug(),
                l0.variantId(),
                l0.sku(),
                l0.productTitle(),
                l0.optionSignature(),
                l0.configurationHash(),
                l0.quantity() + 1,
                l0.baseUnitPricePaise(),
                l0.addons(),
                l0.addonUnitTotalPaise(),
                l0.configuredUnitPricePaise(),
                l0.extendedLineAmountPaise(),
                l0.lineDiscountPaise(),
                l0.allocatedOrderDiscountPaise(),
                l0.totalDiscountPaise(),
                l0.taxableAmountPaise(),
                l0.taxClass(),
                l0.hsnCode(),
                l0.appliedTaxRule(),
                l0.taxBreakdown(),
                l0.finalLinePayablePaise(),
                l0.codAllowed());
        assertThat(codec.verify(
                        withLines(base, List.of(alteredQtyLine, base.lines().get(1))), validSig))
                .isFalse();

        // 3. Personalization tampering ("00" -> "0")
        QuoteAddonSnapshot numAddon = l0.addons().get(1);
        QuoteAddonSnapshot tamperedNumAddon = new QuoteAddonSnapshot(
                numAddon.addonId(),
                numAddon.code(),
                numAddon.type(),
                numAddon.label(),
                "0",
                numAddon.unitPricePaise(),
                numAddon.componentVariantId(),
                numAddon.componentSku());
        QuoteLineSnapshot tamperedPrintLine = new QuoteLineSnapshot(
                l0.lineId(),
                l0.productId(),
                l0.productSlug(),
                l0.variantId(),
                l0.sku(),
                l0.productTitle(),
                l0.optionSignature(),
                l0.configurationHash(),
                l0.quantity(),
                l0.baseUnitPricePaise(),
                List.of(l0.addons().get(0), tamperedNumAddon),
                l0.addonUnitTotalPaise(),
                l0.configuredUnitPricePaise(),
                l0.extendedLineAmountPaise(),
                l0.lineDiscountPaise(),
                l0.allocatedOrderDiscountPaise(),
                l0.totalDiscountPaise(),
                l0.taxableAmountPaise(),
                l0.taxClass(),
                l0.hsnCode(),
                l0.appliedTaxRule(),
                l0.taxBreakdown(),
                l0.finalLinePayablePaise(),
                l0.codAllowed());
        assertThat(codec.verify(
                        withLines(base, List.of(tamperedPrintLine, base.lines().get(1))), validSig))
                .isFalse();

        // 4. Tenant, Quote ID, Cart ID, Cart version, Ownership substitutions
        assertIdentitySubstitutionsFail(base, validSig);
    }

    @Test
    void addressAndOriginSubstitutionsInvalidateSignature() {
        CheckoutQuoteSnapshot base = baselineSnapshot();
        String validSig = codec.sign(base);

        // 5. Address and origin substitutions
        QuoteAddressSnapshot addr = base.deliveryAddress();
        CheckoutQuoteSnapshot tamperedAddr = new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                base.lines(),
                new QuoteAddressSnapshot(
                        addr.addressId(),
                        addr.customerId(),
                        addr.addressVersion(),
                        addr.recipientName(),
                        addr.phone(),
                        "999 Tampered St",
                        addr.line2(),
                        addr.city(),
                        addr.stateCode(),
                        addr.postalCode(),
                        addr.country()),
                base.stockOrigin(),
                base.shipping(),
                base.coupon(),
                base.payment(),
                base.taxContext(),
                base.totals(),
                base.lifecycle());
        assertThat(codec.verify(tamperedAddr, validSig)).isFalse();
        assertThat(codec.verify(tamperedOriginSnapshot(base), validSig)).isFalse();
    }

    @Test
    void shippingCouponCodTaxAndLifecycleTamperingInvalidateSignature() {
        CheckoutQuoteSnapshot base = baselineSnapshot();
        String validSig = codec.sign(base);

        // 6. Shipping & coupon tampering
        QuoteShippingSnapshot ship = base.shipping();
        CheckoutQuoteSnapshot tamperedShip = new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                base.lines(),
                base.deliveryAddress(),
                base.stockOrigin(),
                new QuoteShippingSnapshot(
                        ship.shippingZoneId(),
                        ship.shippingZoneVersion() + 1,
                        ship.method(),
                        ship.flatChargePaise(),
                        ship.slabs(),
                        ship.freeShippingThresholdPaise(),
                        ship.thresholdReached(),
                        ship.shipmentWeightGrams(),
                        ship.selectedSlab(),
                        ship.shippingBeforeDiscountPaise(),
                        ship.shippingDiscountPaise(),
                        ship.netShippingPaise(),
                        ship.shippingTaxablePaise(),
                        ship.shippingTaxBreakdown(),
                        ship.shippingPayablePaise(),
                        ship.configuredShippingTaxRuleId(),
                        ship.appliedShippingTaxRule()),
                base.coupon(),
                base.payment(),
                base.taxContext(),
                base.totals(),
                base.lifecycle());
        assertThat(codec.verify(tamperedShip, validSig)).isFalse();

        QuoteCouponSnapshot c = base.coupon();
        CheckoutQuoteSnapshot tamperedCoupon = new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                base.lines(),
                base.deliveryAddress(),
                base.stockOrigin(),
                base.shipping(),
                new QuoteCouponSnapshot(
                        c.couponId(),
                        c.normalizedCode(),
                        c.couponVersion(),
                        c.discountType(),
                        c.eligibleBasisPaise(),
                        c.merchandiseDiscountPaise() + 100L,
                        c.freeShippingBenefit(),
                        c.eligibleLineIds(),
                        c.excludedLineIds(),
                        c.eligibilityConditions()),
                base.payment(),
                base.taxContext(),
                base.totals(),
                base.lifecycle());
        assertThat(codec.verify(tamperedCoupon, validSig)).isFalse();

        // 7. COD and tax context tampering
        QuotePaymentSnapshot pay = base.payment();
        CheckoutQuoteSnapshot tamperedPay = new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                base.lines(),
                base.deliveryAddress(),
                base.stockOrigin(),
                base.shipping(),
                base.coupon(),
                new QuotePaymentSnapshot(
                        pay.paymentMethod(),
                        pay.storeCodEnabled(),
                        pay.zoneCodEnabled(),
                        !pay.codEligible(),
                        pay.configuredCodFeePaise(),
                        pay.codMinimumPaise(),
                        pay.codMaximumPaise(),
                        pay.allowCustomItems(),
                        pay.codFeePaise(),
                        pay.codTaxablePaise(),
                        pay.codTaxBreakdown(),
                        pay.codPayablePaise(),
                        pay.configuredCodTaxRuleId(),
                        pay.appliedCodTaxRule()),
                base.taxContext(),
                base.totals(),
                base.lifecycle());
        assertThat(codec.verify(tamperedPay, validSig)).isFalse();

        QuoteTaxContextSnapshot tx = base.taxContext();
        CheckoutQuoteSnapshot tamperedTaxCtx = new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                base.lines(),
                base.deliveryAddress(),
                base.stockOrigin(),
                base.shipping(),
                base.coupon(),
                base.payment(),
                new QuoteTaxContextSnapshot(
                        tx.currency(),
                        tx.gstRegistrationType(),
                        !tx.taxInclusivePricing(),
                        tx.taxPolicyVersion(),
                        tx.originStateCode(),
                        tx.destinationStateCode(),
                        tx.supplyType(),
                        tx.stateComponentType(),
                        tx.taxEstimated()),
                base.totals(),
                base.lifecycle());
        assertThat(codec.verify(tamperedTaxCtx, validSig)).isFalse();

        // 8. Creation & expiration timestamp tampering
        Instant shiftedCreated = base.lifecycle().createdAt().plusSeconds(60);
        CheckoutQuoteSnapshot tamperedTime = new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                base.lines(),
                base.deliveryAddress(),
                base.stockOrigin(),
                base.shipping(),
                base.coupon(),
                base.payment(),
                base.taxContext(),
                base.totals(),
                new QuoteLifecycleSnapshot(shiftedCreated, shiftedCreated.plus(Duration.ofMinutes(10))));
        assertThat(codec.verify(tamperedTime, validSig)).isFalse();
    }

    private static CheckoutQuoteSnapshot tamperedOriginSnapshot(CheckoutQuoteSnapshot base) {
        QuoteOriginSnapshot orig = base.stockOrigin();
        return new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                base.lines(),
                base.deliveryAddress(),
                new QuoteOriginSnapshot(
                        orig.locationId(),
                        orig.code(),
                        orig.name(),
                        orig.addressLine1(),
                        orig.addressLine2(),
                        orig.city(),
                        "MH",
                        "400001",
                        orig.countryCode(),
                        orig.version()),
                base.shipping(),
                base.coupon(),
                base.payment(),
                base.taxContext(),
                base.totals(),
                base.lifecycle());
    }

    @Test
    void unsupportedVersionsAndMutableSourceCollectionsAreRejectedOrDefensivelyCopied() {
        CheckoutQuoteSnapshot base = baselineSnapshot();

        assertThatThrownBy(() -> new CheckoutQuoteSnapshot(
                        2,
                        1,
                        base.keyId(),
                        base.identity(),
                        base.lines(),
                        base.deliveryAddress(),
                        base.stockOrigin(),
                        base.shipping(),
                        base.coupon(),
                        base.payment(),
                        base.taxContext(),
                        base.totals(),
                        base.lifecycle()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new CheckoutQuoteSnapshot(
                        1,
                        2,
                        base.keyId(),
                        base.identity(),
                        base.lines(),
                        base.deliveryAddress(),
                        base.stockOrigin(),
                        base.shipping(),
                        base.coupon(),
                        base.payment(),
                        base.taxContext(),
                        base.totals(),
                        base.lifecycle()))
                .isInstanceOf(IllegalArgumentException.class);

        List<QuoteLineSnapshot> mutableLines = new ArrayList<>(base.lines());
        CheckoutQuoteSnapshot copy = new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                mutableLines,
                base.deliveryAddress(),
                base.stockOrigin(),
                base.shipping(),
                base.coupon(),
                base.payment(),
                base.taxContext(),
                base.totals(),
                base.lifecycle());
        mutableLines.clear();
        assertThat(copy.lines()).hasSize(2);
        assertThatThrownBy(() -> copy.lines().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> copy.shipping().slabs().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> copy.coupon().eligibleLineIds().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private CheckoutQuote toPersistedQuote(CheckoutQuoteSnapshot snap, String hash) {
        return new CheckoutQuote(
                snap.identity().quoteId(),
                snap.identity().tenantId(),
                snap.identity().cartId(),
                snap.identity().cartVersion(),
                snap.identity().customerId(),
                snap.identity().guestCartTokenHash(),
                snap.coupon().couponId(),
                snap.shipping().shippingZoneId(),
                snap.taxContext().currency(),
                codec.serializeComponents(snap),
                snap.payment().codFeePaise(),
                snap.totals().grandTotalPaise(),
                codec.serializeAddress(snap.deliveryAddress()),
                snap.taxContext().taxPolicyVersion(),
                snap.lifecycle().expiresAt(),
                hash,
                CheckoutQuoteStatus.ACTIVE,
                snap.lifecycle().createdAt(),
                null);
    }

    private static CheckoutQuoteSnapshot withLines(CheckoutQuoteSnapshot base, List<QuoteLineSnapshot> lines) {
        return new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                base.identity(),
                lines,
                base.deliveryAddress(),
                base.stockOrigin(),
                base.shipping(),
                base.coupon(),
                base.payment(),
                base.taxContext(),
                base.totals(),
                base.lifecycle());
    }

    private static CheckoutQuoteSnapshot withIdentity(CheckoutQuoteSnapshot base, QuoteIdentity identity) {
        QuoteAddressSnapshot addr = identity.ownershipType() == OwnershipType.GUEST
                ? new QuoteAddressSnapshot(
                        null,
                        null,
                        null,
                        base.deliveryAddress().recipientName(),
                        base.deliveryAddress().phone(),
                        base.deliveryAddress().line1(),
                        base.deliveryAddress().line2(),
                        base.deliveryAddress().city(),
                        base.deliveryAddress().stateCode(),
                        base.deliveryAddress().postalCode(),
                        base.deliveryAddress().country())
                : base.deliveryAddress();
        return new CheckoutQuoteSnapshot(
                base.snapshotFormatVersion(),
                base.integrityFormatVersion(),
                base.keyId(),
                identity,
                base.lines(),
                addr,
                base.stockOrigin(),
                base.shipping(),
                base.coupon(),
                base.payment(),
                base.taxContext(),
                base.totals(),
                base.lifecycle());
    }

    private static QuoteTotalsSnapshot withTotalsGrand(QuoteTotalsSnapshot t, long grandTotal) {
        return new QuoteTotalsSnapshot(
                t.baseMerchandiseSubtotalPaise(),
                t.addonSubtotalPaise(),
                t.configuredMerchandiseSubtotalPaise(),
                t.totalLineDiscountPaise(),
                t.totalOrderDiscountPaise(),
                t.totalMerchandiseDiscountPaise(),
                t.totalMerchandiseTaxablePaise() - (t.grandTotalPaise() - grandTotal),
                t.merchandisePayablePaise() - (t.grandTotalPaise() - grandTotal),
                t.ancillaryTaxablePaise(),
                grandTotal - t.totalGstPaise(),
                t.cgstPaise(),
                t.sgstPaise(),
                t.utgstPaise(),
                t.igstPaise(),
                t.totalGstPaise(),
                t.shippingPayablePaise(),
                t.codPayablePaise(),
                grandTotal);
    }

    private void assertIdentitySubstitutionsFail(CheckoutQuoteSnapshot base, String validSig) {
        QuoteIdentity id = base.identity();
        assertThat(codec.verify(
                        withIdentity(
                                base,
                                new QuoteIdentity(
                                        id.quoteId(),
                                        UUID.randomUUID(),
                                        id.cartId(),
                                        id.cartVersion(),
                                        id.ownershipType(),
                                        id.customerId(),
                                        id.guestCartTokenHash())),
                        validSig))
                .isFalse();
        assertThat(codec.verify(
                        withIdentity(
                                base,
                                new QuoteIdentity(
                                        UUID.randomUUID(),
                                        id.tenantId(),
                                        id.cartId(),
                                        id.cartVersion(),
                                        id.ownershipType(),
                                        id.customerId(),
                                        id.guestCartTokenHash())),
                        validSig))
                .isFalse();
        assertThat(codec.verify(
                        withIdentity(
                                base,
                                new QuoteIdentity(
                                        id.quoteId(),
                                        id.tenantId(),
                                        UUID.randomUUID(),
                                        id.cartVersion(),
                                        id.ownershipType(),
                                        id.customerId(),
                                        id.guestCartTokenHash())),
                        validSig))
                .isFalse();
        assertThat(codec.verify(
                        withIdentity(
                                base,
                                new QuoteIdentity(
                                        id.quoteId(),
                                        id.tenantId(),
                                        id.cartId(),
                                        id.cartVersion() + 1,
                                        id.ownershipType(),
                                        id.customerId(),
                                        id.guestCartTokenHash())),
                        validSig))
                .isFalse();
        assertThat(codec.verify(
                        withIdentity(
                                base,
                                new QuoteIdentity(
                                        id.quoteId(),
                                        id.tenantId(),
                                        id.cartId(),
                                        id.cartVersion(),
                                        OwnershipType.GUEST,
                                        null,
                                        "b".repeat(64))),
                        validSig))
                .isFalse();
    }

    private static CheckoutQuoteSnapshot baselineSnapshot() {
        Instant createdAt = Instant.parse("2026-12-07T04:00:00.123456Z");
        Instant expiresAt = createdAt.plus(Duration.ofMinutes(10));
        UUID tenantId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID quoteId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        UUID cartId = UUID.fromString("33333333-3333-3333-3333-333333333333");
        UUID customerId = UUID.fromString("44444444-4444-4444-4444-444444444444");
        UUID addressId = UUID.fromString("55555555-5555-5555-5555-555555555555");
        UUID originId = UUID.fromString("66666666-6666-6666-6666-666666666666");
        UUID zoneId = UUID.fromString("77777777-7777-7777-7777-777777777777");
        UUID couponId = UUID.fromString("88888888-8888-8888-8888-888888888888");
        UUID merchTaxRuleId = UUID.fromString("99999999-9999-9999-9999-999999999999");
        UUID shipTaxRuleId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        UUID codTaxRuleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        UUID prod1 = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
        UUID prod2 = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");

        QuoteTaxRuleSnapshot merchRule = new QuoteTaxRuleSnapshot(
                merchTaxRuleId,
                1L,
                ProductTaxClass.STANDARD,
                "61091000",
                1200,
                Instant.parse("2026-01-01T00:00:00Z"),
                null);
        QuoteTaxRuleSnapshot ancRule = new QuoteTaxRuleSnapshot(
                shipTaxRuleId,
                2L,
                ProductTaxClass.STANDARD,
                "996812",
                1800,
                Instant.parse("2026-01-01T00:00:00Z"),
                null);
        QuoteTaxRuleSnapshot codRule = new QuoteTaxRuleSnapshot(
                codTaxRuleId,
                1L,
                ProductTaxClass.STANDARD,
                "998599",
                1800,
                Instant.parse("2026-01-01T00:00:00Z"),
                null);

        QuoteLineSnapshot line1 = baselineLine1(prod1, merchRule);
        QuoteLineSnapshot line2 = baselineLine2(prod2, merchRule);

        QuoteTotalsSnapshot totals = new QuoteTotalsSnapshot(
                190_000L, 25_000L, 215_000L, 0L, 10_000L, 10_000L, 205_000L, 229_600L, 15_000L, 220_000L, 13_650L,
                13_650L, 0L, 0L, 27_300L, 11_800L, 5_900L, 247_300L);

        return new CheckoutQuoteSnapshot(
                1,
                1,
                CheckoutQuoteIntegrityCodec.KEY_ID,
                new QuoteIdentity(quoteId, tenantId, cartId, 4L, OwnershipType.ACCOUNT, customerId, null),
                List.of(line1, line2),
                new QuoteAddressSnapshot(
                        addressId,
                        customerId,
                        2L,
                        "Asha Rao",
                        "9876543210",
                        "42 MG Road",
                        "Apt 3B",
                        "Bengaluru",
                        "KA",
                        "560001",
                        "IN"),
                new QuoteOriginSnapshot(
                        originId,
                        "blr-main",
                        "Bengaluru Hub",
                        "1 Warehouse Way",
                        null,
                        "Bengaluru",
                        "KA",
                        "560001",
                        "IN",
                        1L),
                baselineShipping(zoneId, shipTaxRuleId, ancRule),
                baselineCoupon(couponId, prod1, prod2, line1.lineId(), line2.lineId()),
                baselinePayment(codTaxRuleId, codRule),
                new QuoteTaxContextSnapshot(
                        "INR",
                        GstRegistrationType.REGULAR,
                        false,
                        1L,
                        "KA",
                        "KA",
                        SupplyType.INTRA_STATE,
                        StateTaxComponentType.SGST,
                        false),
                totals,
                new QuoteLifecycleSnapshot(createdAt, expiresAt));
    }

    private static QuoteLineSnapshot baselineLine1(UUID prod1, QuoteTaxRuleSnapshot merchRule) {
        UUID var1 = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
        UUID addonName = UUID.fromString("12121212-1212-1212-1212-121212121212");
        UUID addonNum = UUID.fromString("13131313-1313-1313-1313-131313131313");
        return new QuoteLineSnapshot(
                "00000000-0000-0000-0000-000000000001",
                prod1,
                "home-jersey",
                var1,
                "SKU-1",
                "Home Jersey",
                "SIZE=L",
                "1".repeat(64),
                1,
                100_000L,
                List.of(
                        new QuoteAddonSnapshot(
                                addonName, "player_name", AddonType.TEXT, "Name", "RIVALDO", 10_000L, null, null),
                        new QuoteAddonSnapshot(
                                addonNum, "player_num", AddonType.NUMBER, "Number", "00", 5_000L, null, null)),
                15_000L,
                115_000L,
                115_000L,
                0L,
                5_000L,
                5_000L,
                110_000L,
                ProductTaxClass.STANDARD,
                "61091000",
                merchRule,
                new QuoteTaxBreakdown(
                        6_600L,
                        6_600L,
                        0L,
                        0L,
                        13_200L,
                        1200,
                        SupplyType.INTRA_STATE,
                        StateTaxComponentType.SGST,
                        TaxTreatment.REGULAR_TAXABLE,
                        false,
                        false),
                123_200L,
                true);
    }

    private static QuoteLineSnapshot baselineLine2(UUID prod2, QuoteTaxRuleSnapshot merchRule) {
        UUID var2 = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");
        UUID addonNum = UUID.fromString("13131313-1313-1313-1313-131313131313");
        UUID addonPatch = UUID.fromString("14141414-1414-1414-1414-141414141414");
        UUID patchVar = UUID.fromString("15151515-1515-1515-1515-151515151515");
        return new QuoteLineSnapshot(
                "00000000-0000-0000-0000-000000000002",
                prod2,
                "away-jersey",
                var2,
                "SKU-2",
                "Away Jersey",
                "SIZE=M",
                "2".repeat(64),
                1,
                90_000L,
                List.of(
                        new QuoteAddonSnapshot(
                                addonNum, "player_num", AddonType.NUMBER, "Number", "07", 5_000L, null, null),
                        new QuoteAddonSnapshot(
                                addonPatch,
                                "ucl_patch",
                                AddonType.OPTION_COMPONENT,
                                "Patch",
                                "UCL",
                                5_000L,
                                patchVar,
                                "PATCH-UCL")),
                10_000L,
                100_000L,
                100_000L,
                0L,
                5_000L,
                5_000L,
                95_000L,
                ProductTaxClass.STANDARD,
                "61091000",
                merchRule,
                new QuoteTaxBreakdown(
                        5_700L,
                        5_700L,
                        0L,
                        0L,
                        11_400L,
                        1200,
                        SupplyType.INTRA_STATE,
                        StateTaxComponentType.SGST,
                        TaxTreatment.REGULAR_TAXABLE,
                        false,
                        false),
                106_400L,
                true);
    }

    private static QuoteShippingSnapshot baselineShipping(
            UUID zoneId, UUID shipTaxRuleId, QuoteTaxRuleSnapshot ancRule) {
        QuoteWeightSlabSnapshot slab1 = new QuoteWeightSlabSnapshot(0, 500, 10_000L);
        QuoteWeightSlabSnapshot slab2 = new QuoteWeightSlabSnapshot(500, 1000, 20_000L);
        return new QuoteShippingSnapshot(
                zoneId,
                3L,
                Method.WEIGHT_SLAB,
                0L,
                List.of(slab1, slab2),
                300_000L,
                false,
                400,
                slab1,
                10_000L,
                0L,
                10_000L,
                10_000L,
                new QuoteTaxBreakdown(
                        900L,
                        900L,
                        0L,
                        0L,
                        1_800L,
                        1800,
                        SupplyType.INTRA_STATE,
                        StateTaxComponentType.SGST,
                        TaxTreatment.REGULAR_TAXABLE,
                        false,
                        false),
                11_800L,
                shipTaxRuleId,
                ancRule);
    }

    private static QuoteCouponSnapshot baselineCoupon(
            UUID couponId, UUID prod1, UUID prod2, String lineId1, String lineId2) {
        return new QuoteCouponSnapshot(
                couponId,
                "SAVE100",
                1L,
                CouponDiscountType.FIXED,
                215_000L,
                10_000L,
                false,
                List.of(lineId1, lineId2),
                List.of(),
                new QuoteCouponConditionsSnapshot(
                        10_000L,
                        null,
                        null,
                        100_000L,
                        Instant.parse("2026-01-01T00:00:00Z"),
                        Instant.parse("2027-01-01T00:00:00Z"),
                        100,
                        2,
                        false,
                        true,
                        List.of(
                                new QuotePromotionRuleSnapshot(PromotionRuleType.INCLUDE_PRODUCT, prod1, null),
                                new QuotePromotionRuleSnapshot(PromotionRuleType.INCLUDE_PRODUCT, prod2, null))));
    }

    private static QuotePaymentSnapshot baselinePayment(UUID codTaxRuleId, QuoteTaxRuleSnapshot codRule) {
        return new QuotePaymentSnapshot(
                QuotePaymentMethod.COD,
                true,
                true,
                true,
                5_000L,
                10_000L,
                500_000L,
                true,
                5_000L,
                5_000L,
                new QuoteTaxBreakdown(
                        450L,
                        450L,
                        0L,
                        0L,
                        900L,
                        1800,
                        SupplyType.INTRA_STATE,
                        StateTaxComponentType.SGST,
                        TaxTreatment.REGULAR_TAXABLE,
                        false,
                        false),
                5_900L,
                codTaxRuleId,
                codRule);
    }

    private static CheckoutQuoteSnapshot baselineSnapshotWithIdenticalIds(CheckoutQuoteSnapshot s) {
        return new CheckoutQuoteSnapshot(
                s.snapshotFormatVersion(),
                s.integrityFormatVersion(),
                s.keyId(),
                s.identity(),
                List.copyOf(s.lines()),
                s.deliveryAddress(),
                s.stockOrigin(),
                s.shipping(),
                s.coupon(),
                s.payment(),
                s.taxContext(),
                s.totals(),
                s.lifecycle());
    }
}
