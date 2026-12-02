package com.commerceos.inventory.internal.persistence;

import com.commerceos.inventory.internal.config.InventoryProperties;
import com.commerceos.shared.web.KeysetCursorCodec;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Inventory keyset pagination cursor wrapper backed by shared {@link KeysetCursorCodec}.
 */
@Component
public class InventoryCursorCodec {

    private final KeysetCursorCodec delegate;

    @Autowired
    public InventoryCursorCodec(InventoryProperties properties, Environment environment) {
        this(
                properties != null ? properties.cursorHmacKey() : null,
                environment != null
                        && Arrays.asList(environment.getActiveProfiles()).contains("prod"));
    }

    public InventoryCursorCodec(String configuredKeyBase64, boolean prodProfileActive) {
        this.delegate = KeysetCursorCodec.fromConfiguredOrEphemeral(
                configuredKeyBase64, "commerceos.inventory.cursor-hmac-key", prodProfileActive);
    }

    public String encode(UUID tenantId, String scope, String filterFingerprint, Instant timestamp, UUID id) {
        return delegate.encode(tenantId, scope, filterFingerprint, timestamp, id);
    }

    public DecodedCursor decodeAndVerify(String rawCursor, UUID tenantId, String scope, String filterFingerprint) {
        return delegate.decodeAndVerify(rawCursor, tenantId, scope, filterFingerprint);
    }
}
