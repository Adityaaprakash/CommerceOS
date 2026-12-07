package com.commerceos.orders.internal.persistence;

import com.commerceos.orders.internal.config.OrderProperties;
import com.commerceos.orders.internal.config.OrderStartupValidator;
import com.commerceos.shared.web.KeysetCursorCodec;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * HMAC-SHA256 keyset pagination cursor codec and domain-separated guest-order token digest helper.
 */
@Component
public class OrderCursorCodec {

    private final KeysetCursorCodec cursorDelegate;
    private final KeysetCursorCodec guestTokenDelegate;

    @Autowired
    public OrderCursorCodec(OrderProperties properties, Environment environment) {
        this(
                properties != null ? properties.cursorHmacKey() : null,
                OrderStartupValidator.effectiveGuestKey(properties),
                environment != null
                        && Arrays.asList(environment.getActiveProfiles()).contains("prod"));
    }

    public OrderCursorCodec(String cursorKeyBase64, String guestKeyBase64, boolean prodProfileActive) {
        this.cursorDelegate = KeysetCursorCodec.fromConfiguredOrEphemeral(
                cursorKeyBase64, "commerceos.orders.cursor-hmac-key", prodProfileActive);
        this.guestTokenDelegate = KeysetCursorCodec.fromConfiguredOrEphemeral(
                guestKeyBase64, "commerceos.orders.guest-token-hmac-key", prodProfileActive);
    }

    public String encodeCursor(UUID tenantId, String scope, String filterFingerprint, Instant timestamp, UUID id) {
        return cursorDelegate.encode(tenantId, scope, filterFingerprint, timestamp, id);
    }

    public DecodedCursor decodeAndVerifyCursor(
            String rawCursor, UUID tenantId, String scope, String filterFingerprint) {
        if (rawCursor == null || rawCursor.isBlank()) {
            return null;
        }
        return cursorDelegate.decodeAndVerify(rawCursor, tenantId, scope, filterFingerprint);
    }

    public String hmacGuestHex(String payload) {
        return guestTokenDelegate.hmacSha256Hex(payload);
    }
}
