package com.commerceos.platformops.internal.entitlement;

import com.commerceos.platformops.application.PlanModels.PlanEntitlement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Bounded, stamp-keyed plan entitlement matrix cache with explicit post-commit invalidation and
 * optional best-effort Redis epoch coordination. PostgreSQL remains authoritative because every
 * cache lookup includes the live PostgreSQL plan status, plan {@code updated_at}, and aggregate
 * entitlement row stamp ({@code count + max(updated_at)}).
 */
@Service
public class EntitlementCacheService {

    private static final Logger log = LoggerFactory.getLogger(EntitlementCacheService.class);
    private static final String TENANT_EPOCH_PREFIX = "cos:ent:v1:tenant:";
    private static final Duration ENTRY_TTL = Duration.ofMinutes(5);
    private static final Duration EPOCH_TTL = Duration.ofHours(24);
    private static final int MAX_ENTRIES = 256;

    public record PlanMatrixCacheKey(
            UUID planId,
            String planStatus,
            Instant planUpdatedAt,
            long entitlementCount,
            Instant entitlementMaxUpdatedAt) {}

    private record CachedMatrix(Map<String, PlanEntitlement> entitlementsByCode, Instant expiresAt) {}

    private final Clock clock;
    private final StringRedisTemplate redisTemplate;
    private final Map<PlanMatrixCacheKey, CachedMatrix> matrixCache;
    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();
    private final AtomicLong invalidations = new AtomicLong();

    public EntitlementCacheService(Clock clock, ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.redisTemplate = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        this.matrixCache = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<PlanMatrixCacheKey, CachedMatrix> eldest) {
                return size() > MAX_ENTRIES;
            }
        });
    }

    public Map<String, PlanEntitlement> getOrLoadPlanMatrix(
            PlanMatrixCacheKey key, Supplier<Map<String, PlanEntitlement>> loader) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(loader, "loader must not be null");
        Instant now = clock.instant();
        CachedMatrix cached = matrixCache.get(key);
        if (cached != null && now.isBefore(cached.expiresAt())) {
            cacheHits.incrementAndGet();
            return cached.entitlementsByCode();
        }
        if (cached != null) {
            matrixCache.remove(key, cached);
        }
        cacheMisses.incrementAndGet();
        Map<String, PlanEntitlement> loaded = Collections.unmodifiableMap(new LinkedHashMap<>(loader.get()));
        matrixCache.put(key, new CachedMatrix(loaded, now.plus(ENTRY_TTL)));
        return loaded;
    }

    public void invalidateTenant(UUID tenantId) {
        if (tenantId == null) {
            return;
        }
        invalidations.incrementAndGet();
        if (redisTemplate != null) {
            try {
                String key = TENANT_EPOCH_PREFIX + tenantId + ":epoch";
                redisTemplate.opsForValue().increment(key);
                redisTemplate.expire(key, EPOCH_TTL);
            } catch (DataAccessException ex) {
                log.warn(
                        "Best-effort Redis entitlement invalidation skipped [err={}]",
                        ex.getClass().getSimpleName());
            }
        }
    }

    public void invalidatePlan(UUID planId) {
        if (planId == null) {
            return;
        }
        invalidations.incrementAndGet();
        synchronized (matrixCache) {
            matrixCache.keySet().removeIf(k -> planId.equals(k.planId()));
        }
    }

    public void invalidateAll() {
        invalidations.incrementAndGet();
        matrixCache.clear();
    }

    public long cacheHits() {
        return cacheHits.get();
    }

    public long cacheMisses() {
        return cacheMisses.get();
    }

    public long invalidations() {
        return invalidations.get();
    }
}
