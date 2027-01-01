package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.platformops.application.BillingInterval;
import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator.Action;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator.CurrentSubscriptionSnapshot;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator.EventObservation;
import com.commerceos.platformops.internal.billing.PlatformBillingPayloadCodec;
import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
import com.commerceos.platformops.internal.billing.PlatformBillingWebhookVerifier;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/**
 * Unit verification for Phase 10D.3: constant-time raw-body HMAC verification, rotation grace,
 * envelope payload encryption with AAD binding, and out-of-order / terminal-state safety.
 */
class PlatformBillingWebhookAndReconciliationUnitTests {

    private static final Instant NOW = Instant.parse("2027-01-01T10:00:00Z");

    @Test
    void verifiesRawBytesConstantTimeAndRejectsTamperingOrWrongSecret() throws Exception {
        PlatformBillingWebhookVerifier verifier = new PlatformBillingWebhookVerifier();
        String primary = "plat-wh-" + UUID.randomUUID();
        String previous = "plat-prev-" + UUID.randomUUID();
        String commerceSecret = "comm-wh-" + UUID.randomUUID();
        byte[] raw = "{\"event\":\"subscription.charged\"}".getBytes(StandardCharsets.UTF_8);
        byte[] whitespaceTampered = "{ \"event\":\"subscription.charged\"}".getBytes(StandardCharsets.UTF_8);

        String primarySig = hmacHex(primary, raw);
        String prevSig = hmacHex(previous, raw);
        String commerceSig = hmacHex(commerceSecret, raw);

        assertThat(verifier.verifyWithRotation(primary, previous, raw, primarySig))
                .isTrue();
        assertThat(verifier.verifyWithRotation(primary, previous, raw, prevSig)).isTrue();
        assertThat(verifier.verifyWithRotation(primary, previous, whitespaceTampered, primarySig))
                .isFalse();
        assertThat(verifier.verifyWithRotation(primary, previous, raw, commerceSig))
                .isFalse();
        assertThat(verifier.verifyWithRotation(primary, previous, raw, "not-hex"))
                .isFalse();
        assertThat(verifier.verifyWithRotation(primary, previous, raw, null)).isFalse();
    }

    @Test
    void encryptsAndDecryptsPayloadWithAadBindingAndSupportsRotation() {
        byte[] key1 = new byte[32];
        byte[] key2 = new byte[32];
        new SecureRandom().nextBytes(key1);
        new SecureRandom().nextBytes(key2);
        String b64Key1 = Base64.getEncoder().encodeToString(key1);
        String b64Key2 = Base64.getEncoder().encodeToString(key2);

        PlatformBillingPayloadCodec writer = new PlatformBillingPayloadCodec(props("kek-1", b64Key1, Map.of()));
        UUID eventId = UUID.randomUUID();
        var encoded = writer.encode(eventId, "RAZORPAY", "TEST", "{\"eventType\":\"subscription.activated\"}");
        assertThat(encoded.keyId()).isEqualTo("kek-1");
        assertThat(encoded.storedPayload()).startsWith("env:v1:kek-1:");

        PlatformBillingPayloadCodec rotatedReader =
                new PlatformBillingPayloadCodec(props("kek-2", b64Key2, Map.of("kek-1", b64Key1)));
        assertThat(rotatedReader.decode(eventId, "RAZORPAY", "TEST", encoded.storedPayload(), encoded.keyId()))
                .contains("subscription.activated");
        assertThatThrownBy(() -> rotatedReader.decode(
                        UUID.randomUUID(), "RAZORPAY", "TEST", encoded.storedPayload(), encoded.keyId()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void protectsAgainstOutOfOrderTerminalResurrectionDuplicateRenewalsAndPlanMismatch() {
        CurrentSubscriptionSnapshot active = new CurrentSubscriptionSnapshot(
                SubscriptionState.ACTIVE,
                BillingInterval.MONTHLY,
                NOW.minus(Duration.ofDays(10)),
                NOW.plus(Duration.ofDays(20)),
                NOW.minus(Duration.ofDays(10)),
                NOW.plus(Duration.ofDays(20)),
                "pay_latest",
                null,
                NOW.minus(Duration.ofHours(2)),
                "plan_Growth01");

        // Delayed pending event earlier than lastTransitionAt cannot regress ACTIVE.
        var stalePending = new EventObservation(
                "subscription.pending",
                "pending",
                "plan_Growth01",
                null,
                null,
                null,
                null,
                null,
                NOW.minus(Duration.ofHours(4)),
                1,
                false);
        assertThat(PlatformBillingEventTranslator.evaluate(active, stalePending, NOW)
                        .action())
                .isEqualTo(Action.IGNORE_NOOP);

        // Duplicate renewal payment ID is idempotent.
        var dupCharge = new EventObservation(
                "subscription.charged",
                "active",
                "plan_Growth01",
                "pay_latest",
                "captured",
                NOW.minus(Duration.ofDays(10)),
                NOW.plus(Duration.ofDays(20)),
                null,
                NOW,
                1,
                true);
        assertThat(PlatformBillingEventTranslator.evaluate(active, dupCharge, NOW)
                        .action())
                .isEqualTo(Action.IGNORE_NOOP);

        // Mismatched provider plan ID escalates to RECONCILIATION_REQUIRED.
        var wrongPlan = new EventObservation(
                "subscription.activated",
                "active",
                "plan_Tampered99",
                "pay_new",
                "captured",
                NOW,
                NOW.plus(Duration.ofDays(30)),
                null,
                NOW,
                1,
                true);
        assertThat(PlatformBillingEventTranslator.evaluate(active, wrongPlan, NOW)
                        .action())
                .isEqualTo(Action.RECONCILIATION_REQUIRED);

        // Terminal CANCELLED cannot be resurrected by late activated event.
        CurrentSubscriptionSnapshot cancelled = new CurrentSubscriptionSnapshot(
                SubscriptionState.CANCELLED,
                BillingInterval.MONTHLY,
                NOW.minus(Duration.ofDays(30)),
                NOW.minus(Duration.ofDays(1)),
                NOW.minus(Duration.ofDays(30)),
                NOW.minus(Duration.ofDays(1)),
                "pay_old",
                null,
                NOW.minus(Duration.ofHours(1)),
                "plan_Growth01");
        var lateActivated = new EventObservation(
                "subscription.activated",
                "active",
                "plan_Growth01",
                "pay_late",
                "captured",
                NOW,
                NOW.plus(Duration.ofDays(30)),
                null,
                NOW,
                1,
                true);
        assertThat(PlatformBillingEventTranslator.evaluate(cancelled, lateActivated, NOW)
                        .action())
                .isEqualTo(Action.IGNORE_NOOP);

        // Authenticated without payment evidence never activates.
        CurrentSubscriptionSnapshot trialing = new CurrentSubscriptionSnapshot(
                SubscriptionState.TRIALING,
                BillingInterval.MONTHLY,
                NOW.minus(Duration.ofDays(2)),
                NOW.plus(Duration.ofDays(12)),
                null,
                null,
                null,
                null,
                NOW.minus(Duration.ofDays(2)),
                "plan_Growth01");
        var authed = new EventObservation(
                "subscription.authenticated",
                "authenticated",
                "plan_Growth01",
                null,
                null,
                null,
                null,
                null,
                NOW,
                0,
                false);
        assertThat(PlatformBillingEventTranslator.evaluate(trialing, authed, NOW)
                        .action())
                .isEqualTo(Action.RECORD_MANDATE_AUTHORIZED);
    }

    @Test
    void computesExactProvisionalIntraAndInterStateGstFiscalSeriesAndGraceBounds() {
        var unconfigured = com.commerceos.platformops.internal.billing.SaasBillingTaxCalculator.compute(
                149900L, 1800, "", "", "KA", true);
        assertThat(unconfigured.supplyType()).isEqualTo("UNCONFIGURED_PROVISIONAL");
        assertThat(unconfigured.taxPaise()).isZero();
        assertThat(unconfigured.totalAmountPaise()).isEqualTo(149900L);
        assertThat(unconfigured.provisional()).isTrue();

        var intra = com.commerceos.platformops.internal.billing.SaasBillingTaxCalculator.compute(
                149900L, 1800, "29AABCC1234D1Z5", "KA", "KA", true);
        assertThat(intra.supplyType()).isEqualTo("INTRA_STATE");
        assertThat(intra.cgstPaise() + intra.sgstPaise()).isEqualTo(intra.taxPaise());
        assertThat(intra.igstPaise()).isZero();
        assertThat(intra.totalAmountPaise()).isEqualTo(149900L + intra.taxPaise());

        var inter = com.commerceos.platformops.internal.billing.SaasBillingTaxCalculator.compute(
                149900L, 1800, "29AABCC1234D1Z5", "KA", "MH", true);
        assertThat(inter.supplyType()).isEqualTo("INTER_STATE");
        assertThat(inter.igstPaise()).isEqualTo(inter.taxPaise());
        assertThat(inter.cgstPaise()).isZero();

        assertThat(com.commerceos.platformops.internal.billing.SaasBillingTaxCalculator.fiscalSeries(
                        Instant.parse("2027-01-01T00:00:00Z")))
                .isEqualTo("FY26-27");
        assertThat(com.commerceos.platformops.internal.billing.SaasBillingTaxCalculator.fiscalSeries(
                        Instant.parse("2027-04-01T00:00:00Z")))
                .isEqualTo("FY27-28");
        assertThat(com.commerceos.platformops.internal.billing.SaasBillingTaxCalculator.formatInvoiceNumber(
                        "COS", "FY26-27", 7L))
                .isEqualTo("COS-26-27-00007");

        // Grace expiry boundary and bounded retry backoff.
        assertThat(PlatformBillingEventTranslator.isGraceExpired(SubscriptionState.PAST_DUE, NOW, NOW.minusSeconds(1)))
                .isFalse();
        assertThat(PlatformBillingEventTranslator.isGraceExpired(SubscriptionState.PAST_DUE, NOW, NOW))
                .isTrue();
        assertThat(PlatformBillingEventTranslator.computeBoundedRetryAt(1, 24, 72, NOW))
                .isEqualTo(NOW.plus(Duration.ofHours(24)));
        assertThat(PlatformBillingEventTranslator.computeBoundedRetryAt(2, 24, 72, NOW))
                .isEqualTo(NOW.plus(Duration.ofHours(48)));
        assertThat(PlatformBillingEventTranslator.computeBoundedRetryAt(5, 24, 72, NOW))
                .isEqualTo(NOW.plus(Duration.ofHours(72)));
        assertThat(PlatformBillingEventTranslator.isPreDebitDue(
                        SubscriptionState.ACTIVE, NOW.plus(Duration.ofHours(20)), 24, NOW))
                .isTrue();
        assertThat(PlatformBillingEventTranslator.isPreDebitDue(
                        SubscriptionState.ACTIVE, NOW.plus(Duration.ofHours(30)), 24, NOW))
                .isFalse();
    }

    private static PlatformBillingProperties props(String kekId, String key, Map<String, String> prev) {
        return new PlatformBillingProperties(
                true, "RAZORPAY", "TEST", kekId, key, prev, null, null, 120, 10, null, null, null, Map.of());
    }

    private static String hmacHex(String secret, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data));
    }
}
