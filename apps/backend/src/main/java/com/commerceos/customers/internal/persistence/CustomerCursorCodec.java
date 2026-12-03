package com.commerceos.customers.internal.persistence;

import com.commerceos.customers.internal.config.CustomersProperties;
import com.commerceos.shared.web.KeysetCursorCodec;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Customer directory and privacy queue HMAC keyset pagination cursor codec backed by shared
 * {@link KeysetCursorCodec}.
 */
@Component
public class CustomerCursorCodec {

    private final KeysetCursorCodec delegate;

    @Autowired
    public CustomerCursorCodec(CustomersProperties properties, Environment environment) {
        this(
                properties != null ? properties.cursorHmacKey() : null,
                environment != null
                        && Arrays.asList(environment.getActiveProfiles()).contains("prod"));
    }

    public CustomerCursorCodec(String configuredKeyBase64, boolean prodProfileActive) {
        this.delegate = KeysetCursorCodec.fromConfiguredOrEphemeral(
                configuredKeyBase64, "commerceos.customers.cursor-hmac-key", prodProfileActive);
    }

    public String encode(UUID tenantId, String scope, String filterFingerprint, Instant timestamp, UUID id) {
        return delegate.encode(tenantId, scope, filterFingerprint, timestamp, id);
    }

    public DecodedCursor decodeAndVerify(String rawCursor, UUID tenantId, String scope, String filterFingerprint) {
        if (rawCursor == null || rawCursor.isBlank()) {
            return null;
        }
        return delegate.decodeAndVerify(rawCursor, tenantId, scope, filterFingerprint);
    }

    public String hmacHex(String payload) {
        return delegate.hmacSha256Hex(payload);
    }
}
