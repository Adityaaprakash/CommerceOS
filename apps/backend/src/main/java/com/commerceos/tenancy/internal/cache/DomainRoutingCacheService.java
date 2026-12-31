package com.commerceos.tenancy.internal.cache;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * Host-scoped, monotonically fenced Redis invalidation coordinator for custom-domain routing
 * epochs. Uses SHA-256 hashed host keys ({@code cos:dom:v1:host:{digest}:{fence,rev}}) and atomic
 * Lua compare-and-set scripts to handle duplicate and out-of-order outbox deliveries cleanly.
 * Never issues {@code FLUSHDB}, {@code FLUSHALL}, or global key scans.
 *
 * <p>Authoritative host routing eligibility in {@code TenantHostResolver} always reads PostgreSQL
 * {@code resolve_verified_domain} directly so disconnection fails closed immediately even when
 * Redis is unreachable or outbox delivery is delayed.
 */
@Service
public class DomainRoutingCacheService {

    private static final String KEY_PREFIX = "cos:dom:v1:host:";
    private static final long FENCE_TTL_MS = Duration.ofHours(24).toMillis();
    private static final HexFormat HEX = HexFormat.of();
    private static final Logger log = LoggerFactory.getLogger(DomainRoutingCacheService.class);

    private static final String FENCED_INVALIDATE_LUA = """
            local cur = tonumber(redis.call('GET', KEYS[1]))
            local incoming = tonumber(ARGV[1])
            if cur and incoming < cur then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            redis.call('DEL', KEYS[2])
            redis.call('INCR', KEYS[3])
            return 1
            """;

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> fencedInvalidateScript;

    public DomainRoutingCacheService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.fencedInvalidateScript = new DefaultRedisScript<>(FENCED_INVALIDATE_LUA, Long.class);
    }

    /**
     * Strict fenced invalidation executed by the durable outbox handler. Propagates Redis errors
     * so {@code OutboxCoordinator} retries with exponential backoff until Redis recovers.
     */
    public boolean invalidateHostFencedStrict(String normalizedHost, long versionSeq) {
        String cleanHost = normalizeKeyHost(normalizedHost);
        Long res = redisTemplate.execute(
                fencedInvalidateScript,
                List.of(fenceKey(cleanHost), entryKey(cleanHost), revKey(cleanHost)),
                Long.toString(versionSeq),
                Long.toString(FENCE_TTL_MS));
        return res != null && res == 1L;
    }

    /**
     * Best-effort post-commit invalidation hint for low latency. Failures are logged and ignored
     * because authoritative routing always checks PostgreSQL and the durable outbox retries.
     */
    public boolean invalidateHostFencedBestEffort(String normalizedHost, long versionSeq) {
        try {
            return invalidateHostFencedStrict(normalizedHost, versionSeq);
        } catch (DataAccessException ex) {
            log.warn(
                    "Best-effort domain routing cache invalidation failed; durable outbox will retry [err={}]",
                    ex.getClass().getSimpleName());
            return false;
        }
    }

    public static String fenceKey(String normalizedHost) {
        return KEY_PREFIX + hostDigest(normalizedHost) + ":fence";
    }

    public static String entryKey(String normalizedHost) {
        return KEY_PREFIX + hostDigest(normalizedHost) + ":entry";
    }

    public static String revKey(String normalizedHost) {
        return KEY_PREFIX + hostDigest(normalizedHost) + ":rev";
    }

    public static String hostDigest(String normalizedHost) {
        String clean = normalizeKeyHost(normalizedHost);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(clean.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String normalizeKeyHost(String normalizedHost) {
        if (normalizedHost == null || normalizedHost.isBlank()) {
            throw new IllegalArgumentException("normalizedHost must not be blank");
        }
        return normalizedHost.trim().toLowerCase(Locale.ROOT);
    }
}
