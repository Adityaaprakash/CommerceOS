package com.commerceos.fulfilment.internal.provider;

import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.internal.config.ShippingProperties;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Tenant- and connection-version-scoped Shiprocket bearer JWT cache backed by Redis with
 * per-connection coordination locks, automatic invalidation on credential rotation (via
 * {@code credentialVersion} key segment), and immediate eviction upon {@code 401 Unauthorized}.
 */
@Service
public class ShiprocketTokenService {

    private static final String KEY_PREFIX = "shiprocket:token:v1:";

    private final StringRedisTemplate redisTemplate;
    private final ShippingProperties properties;
    private final ConcurrentHashMap<String, Object> localLocks = new ConcurrentHashMap<>();

    public ShiprocketTokenService(StringRedisTemplate redisTemplate, ShippingProperties properties) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    public String getOrAcquireToken(
            UUID tenantId,
            UUID connectionId,
            long credentialVersion,
            ShippingMode mode,
            Supplier<String> freshLoginSupplier) {
        String key = cacheKey(tenantId, connectionId, credentialVersion, mode);
        String cached = safeGet(key);
        if (cached != null && !cached.isBlank()) {
            return cached;
        }
        Object lock = localLocks.computeIfAbsent(key, ignored -> new Object());
        synchronized (lock) {
            String doubleChecked = safeGet(key);
            if (doubleChecked != null && !doubleChecked.isBlank()) {
                return doubleChecked;
            }
            String token = freshLoginSupplier.get();
            if (token != null && !token.isBlank()) {
                safeSet(key, token.trim());
            }
            return token;
        }
    }

    public void evictToken(UUID tenantId, UUID connectionId, long credentialVersion, ShippingMode mode) {
        String key = cacheKey(tenantId, connectionId, credentialVersion, mode);
        try {
            redisTemplate.delete(key);
        } catch (RuntimeException ignored) {
            // Redis unavailability degrades gracefully to fresh login without leaking credentials.
        }
    }

    public static String cacheKey(UUID tenantId, UUID connectionId, long credentialVersion, ShippingMode mode) {
        return KEY_PREFIX
                + Objects.requireNonNull(tenantId)
                + ":"
                + Objects.requireNonNull(connectionId)
                + ":"
                + credentialVersion
                + ":"
                + Objects.requireNonNull(mode).name();
    }

    private String safeGet(String key) {
        try {
            return redisTemplate.opsForValue().get(key);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void safeSet(String key, String token) {
        Duration effectiveTtl =
                properties.shiprocket().tokenTtl().minus(properties.shiprocket().tokenRefreshMargin());
        if (effectiveTtl.isNegative() || effectiveTtl.isZero()) {
            effectiveTtl = Duration.ofHours(1);
        }
        try {
            redisTemplate.opsForValue().set(key, token, effectiveTtl);
        } catch (RuntimeException ignored) {
            // Cache write failure does not break explicit provider call.
        }
    }
}
