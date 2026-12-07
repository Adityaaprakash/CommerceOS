package com.commerceos.checkout.internal.persistence;

import com.commerceos.checkout.domain.CheckoutQuote;
import com.commerceos.checkout.domain.CheckoutQuoteCanonicalizer;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteAddressSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteCouponSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteIdentity;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLifecycleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLineSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteOriginSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePaymentSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteShippingSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxContextSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTotalsSnapshot;
import com.commerceos.checkout.internal.config.CheckoutProperties;
import com.commerceos.shared.web.KeysetCursorCodec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Domain-separated keyed HMAC-SHA256 signer/verifier and strict JSONB codec for
 * {@link CheckoutQuoteSnapshot}.
 *
 * <p>Key rotation policy: checkout quotes carry a 10-minute TTL; rotating the configured signing
 * key immediately invalidates outstanding quotes signed with the prior key.
 */
@Component
public class CheckoutQuoteIntegrityCodec {

    public static final String KEY_ID = "quote-v1";
    public static final String ERASED_ADDRESS_JSON = "{\"erased\":true}";
    private static final String HMAC_ALG = "HmacSHA256";
    private static final byte[] SUBKEY_DOMAIN_LABEL =
            "commerceos:checkout:quote:hmac-key:v1".getBytes(StandardCharsets.UTF_8);
    private static final HexFormat HEX = HexFormat.of();

    private final byte[] derivedSigningKey;
    private final JsonMapper strictMapper;

    @Autowired
    public CheckoutQuoteIntegrityCodec(CheckoutProperties properties, Environment environment, JsonMapper jsonMapper) {
        this(
                resolveMasterKeyBytes(properties, environment),
                Objects.requireNonNull(jsonMapper, "jsonMapper must not be null"));
    }

    public CheckoutQuoteIntegrityCodec(byte[] masterKeyBytes, JsonMapper jsonMapper) {
        if (masterKeyBytes == null || masterKeyBytes.length < KeysetCursorCodec.MIN_HMAC_KEY_BYTES) {
            throw new IllegalArgumentException(
                    "Quote HMAC key must be at least " + KeysetCursorCodec.MIN_HMAC_KEY_BYTES + " bytes (256 bits)");
        }
        this.derivedSigningKey = hmacSha256(masterKeyBytes.clone(), SUBKEY_DOMAIN_LABEL);
        this.strictMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null")
                .rebuild()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
    }

    public String sign(CheckoutQuoteSnapshot snapshot) {
        byte[] canonical = CheckoutQuoteCanonicalizer.canonicalize(snapshot);
        return HEX.formatHex(hmacSha256(derivedSigningKey, canonical));
    }

    public boolean verify(CheckoutQuoteSnapshot snapshot, String expectedHexSignature) {
        if (snapshot == null || expectedHexSignature == null || expectedHexSignature.length() != 64) {
            return false;
        }
        final byte[] provided;
        try {
            provided = HEX.parseHex(expectedHexSignature);
        } catch (IllegalArgumentException ex) {
            return false;
        }
        byte[] actual = hmacSha256(derivedSigningKey, CheckoutQuoteCanonicalizer.canonicalize(snapshot));
        return MessageDigest.isEqual(actual, provided);
    }

    public String serializeComponents(CheckoutQuoteSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        PersistedQuoteComponents doc = new PersistedQuoteComponents(
                snapshot.snapshotFormatVersion(),
                snapshot.integrityFormatVersion(),
                snapshot.keyId(),
                snapshot.identity(),
                snapshot.lines(),
                snapshot.stockOrigin(),
                snapshot.shipping(),
                snapshot.coupon(),
                snapshot.payment(),
                snapshot.taxContext(),
                snapshot.totals(),
                snapshot.lifecycle());
        return strictMapper.writeValueAsString(doc);
    }

    public String serializeAddress(QuoteAddressSnapshot address) {
        Objects.requireNonNull(address, "address must not be null");
        return strictMapper.writeValueAsString(address);
    }

    public CheckoutQuoteSnapshot deserializeAndVerifyConsistency(CheckoutQuote quote) {
        Objects.requireNonNull(quote, "quote must not be null");
        PersistedQuoteComponents comp = strictMapper.readValue(quote.componentsJson(), PersistedQuoteComponents.class);
        QuoteAddressSnapshot addr = strictMapper.readValue(quote.addressSnapshotJson(), QuoteAddressSnapshot.class);

        CheckoutQuoteSnapshot snapshot = new CheckoutQuoteSnapshot(
                comp.snapshotFormatVersion(),
                comp.integrityFormatVersion(),
                comp.keyId(),
                comp.identity(),
                comp.lines(),
                addr,
                comp.stockOrigin(),
                comp.shipping(),
                comp.coupon(),
                comp.payment(),
                comp.taxContext(),
                comp.totals(),
                comp.lifecycle());
        assertColumnsMatchSnapshot(quote, snapshot);
        if (!verify(snapshot, quote.quoteHash())) {
            throw new IllegalStateException("Checkout quote HMAC signature verification failed.");
        }
        return snapshot;
    }

    /**
     * Deserializes a non-erased quote snapshot strictly for DPDP privacy export (without requiring
     * active status), returning empty if the persisted JSONB has already been erased.
     */
    public Optional<CheckoutQuoteSnapshot> tryDeserializeUnverifiedForExport(CheckoutQuote quote) {
        Objects.requireNonNull(quote, "quote must not be null");
        JsonNode compTree = strictMapper.readTree(quote.componentsJson());
        JsonNode addrTree = strictMapper.readTree(quote.addressSnapshotJson());
        if (compTree.path("erased").asBoolean(false) || addrTree.path("erased").asBoolean(false)) {
            return Optional.empty();
        }
        PersistedQuoteComponents comp = strictMapper.readValue(quote.componentsJson(), PersistedQuoteComponents.class);
        QuoteAddressSnapshot addr = strictMapper.readValue(quote.addressSnapshotJson(), QuoteAddressSnapshot.class);
        return Optional.of(new CheckoutQuoteSnapshot(
                comp.snapshotFormatVersion(),
                comp.integrityFormatVersion(),
                comp.keyId(),
                comp.identity(),
                comp.lines(),
                addr,
                comp.stockOrigin(),
                comp.shipping(),
                comp.coupon(),
                comp.payment(),
                comp.taxContext(),
                comp.totals(),
                comp.lifecycle()));
    }

    /**
     * Scrubs customer identifiers, guest digests, and personalized line add-on inputs from
     * persisted JSONB without altering non-personal monetary totals or re-signing {@code quote_hash}.
     */
    public String scrubComponentsForAnonymization(String rawComponentsJson, UUID quoteId) {
        try {
            JsonNode tree = strictMapper.readTree(rawComponentsJson);
            if (!(tree instanceof ObjectNode root)) {
                return "{\"erased\":true,\"quoteId\":\"" + quoteId + "\"}";
            }
            root.put("erased", true);
            if (root.get("identity") instanceof ObjectNode identityNode) {
                identityNode.putNull("customerId");
                identityNode.putNull("guestCartTokenHash");
            }
            if (root.get("lines") instanceof ArrayNode linesNode) {
                for (JsonNode line : linesNode) {
                    if (line instanceof ObjectNode lineObj) {
                        scrubLinePersonalization(lineObj);
                    }
                }
            }
            return strictMapper.writeValueAsString(root);
        } catch (RuntimeException ex) {
            return "{\"erased\":true,\"quoteId\":\"" + quoteId + "\"}";
        }
    }

    private static void scrubLinePersonalization(ObjectNode lineObj) {
        lineObj.put("configurationHash", "erased");
        if (!(lineObj.get("addons") instanceof ArrayNode addonsNode)) {
            return;
        }
        for (JsonNode addon : addonsNode) {
            if (!(addon instanceof ObjectNode addonObj)) {
                continue;
            }
            String type = addonObj.path("type").asString("");
            if ("TEXT".equalsIgnoreCase(type) || "NUMBER".equalsIgnoreCase(type)) {
                addonObj.put("normalizedValue", "[ERASED]");
            }
        }
    }

    private static void assertColumnsMatchSnapshot(CheckoutQuote quote, CheckoutQuoteSnapshot snapshot) {
        QuoteIdentity id = snapshot.identity();
        assertEqual(quote.id(), id.quoteId(), "Quote identity columns do not match signed snapshot.");
        assertEqual(quote.tenantId(), id.tenantId(), "Quote identity columns do not match signed snapshot.");
        assertEqual(quote.cartId(), id.cartId(), "Quote identity columns do not match signed snapshot.");
        assertEqual(quote.cartVersion(), id.cartVersion(), "Quote identity columns do not match signed snapshot.");
        assertEqual(quote.customerId(), id.customerId(), "Quote identity columns do not match signed snapshot.");
        assertEqual(
                quote.guestCartTokenHash(),
                id.guestCartTokenHash(),
                "Quote identity columns do not match signed snapshot.");
        java.util.UUID snapshotCouponId =
                snapshot.coupon() == null ? null : snapshot.coupon().couponId();
        assertEqual(quote.couponId(), snapshotCouponId, "Quote material columns do not match signed snapshot.");
        assertEqual(
                quote.shippingZoneId(),
                snapshot.shipping().shippingZoneId(),
                "Quote material columns do not match signed snapshot.");
        assertEqual(
                quote.currency(),
                snapshot.taxContext().currency(),
                "Quote material columns do not match signed snapshot.");
        assertEqual(
                quote.codFeePaise(),
                snapshot.payment().codFeePaise(),
                "Quote material columns do not match signed snapshot.");
        assertEqual(
                quote.grandTotalPaise(),
                snapshot.totals().grandTotalPaise(),
                "Quote material columns do not match signed snapshot.");
        assertEqual(
                quote.policyVersion(),
                snapshot.taxContext().taxPolicyVersion(),
                "Quote material columns do not match signed snapshot.");
        assertEqual(
                quote.createdAt(),
                snapshot.lifecycle().createdAt(),
                "Quote material columns do not match signed snapshot.");
        assertEqual(
                quote.expiresAt(),
                snapshot.lifecycle().expiresAt(),
                "Quote material columns do not match signed snapshot.");
    }

    private static void assertEqual(Object actual, Object expected, String message) {
        if (!Objects.equals(actual, expected)) {
            throw new IllegalStateException(message);
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(key, HMAC_ALG));
            return mac.doFinal(payload);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Unable to compute checkout quote HMAC.", ex);
        }
    }

    private static byte[] resolveMasterKeyBytes(CheckoutProperties properties, Environment environment) {
        boolean prod = environment != null
                && Arrays.asList(environment.getActiveProfiles()).contains("prod");
        String configured = null;
        if (properties != null) {
            configured = (properties.quoteHmacKey() != null
                            && !properties.quoteHmacKey().isBlank())
                    ? properties.quoteHmacKey()
                    : properties.cursorHmacKey();
        }
        if (configured != null && !configured.isBlank()) {
            return KeysetCursorCodec.decodeAndValidateKey(configured, "commerceos.checkout.quote-hmac-key");
        }
        if (prod) {
            throw new IllegalStateException("Missing required production key: commerceos.checkout.quote-hmac-key");
        }
        byte[] ephemeral = new byte[KeysetCursorCodec.MIN_HMAC_KEY_BYTES];
        new SecureRandom().nextBytes(ephemeral);
        return ephemeral;
    }

    record PersistedQuoteComponents(
            int snapshotFormatVersion,
            int integrityFormatVersion,
            String keyId,
            QuoteIdentity identity,
            List<QuoteLineSnapshot> lines,
            QuoteOriginSnapshot stockOrigin,
            QuoteShippingSnapshot shipping,
            QuoteCouponSnapshot coupon,
            QuotePaymentSnapshot payment,
            QuoteTaxContextSnapshot taxContext,
            QuoteTotalsSnapshot totals,
            QuoteLifecycleSnapshot lifecycle) {}
}
