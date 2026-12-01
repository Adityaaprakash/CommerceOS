package com.commerceos.shared.internal.ratelimit;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.security.IpCidrMatcher;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * Atomic Redis-backed tenant-scoped fixed-window rate limiter for public storefront endpoints.
 * Ignores untrusted {@code X-Forwarded-For} headers unless forwarded headers arrive from a
 * configured trusted proxy CIDR.
 */
@Service
public class RedisPublicRateLimiter implements PublicRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisPublicRateLimiter.class);
    private static final HexFormat HEX = HexFormat.of();
    private static final int MAX_LOCAL_BUCKETS = 10_000;
    private static final String INCR_WITH_TTL_LUA = """
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            local ttl = redis.call('PTTL', KEYS[1])
            return {current, ttl}
            """;

    private final DefaultRedisScript<List<Long>> rateLimitScript;
    private final StringRedisTemplate redisTemplate;
    private final boolean trustForwardedHost;
    private final IpCidrMatcher trustedProxyCidrs;
    private final ConcurrentHashMap<String, LocalBucket> localFallback = new ConcurrentHashMap<>();

    @Autowired
    @SuppressWarnings("unchecked")
    public RedisPublicRateLimiter(
            StringRedisTemplate redisTemplate,
            @Value("${commerceos.tenancy.trust-forwarded-host:false}") boolean trustForwardedHost,
            @Value("${commerceos.tenancy.trusted-proxy-cidrs:}") List<String> trustedProxyCidrs) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.trustForwardedHost = trustForwardedHost;
        this.trustedProxyCidrs = IpCidrMatcher.parse(trustedProxyCidrs);
        DefaultRedisScript<List<Long>> script = new DefaultRedisScript<>();
        script.setScriptText(INCR_WITH_TTL_LUA);
        script.setResultType((Class<List<Long>>) (Class<?>) List.class);
        this.rateLimitScript = script;
    }

    @Override
    public void checkTenantIpLimit(
            String scope,
            UUID tenantId,
            HttpServletRequest request,
            int maxRequests,
            Duration window,
            OutagePolicy outagePolicy) {
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(window, "window must not be null");
        Objects.requireNonNull(outagePolicy, "outagePolicy must not be null");
        if (maxRequests < 1 || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("Rate limit bounds must be positive.");
        }

        String clientIp = resolveClientIp(request);
        String key = buildHashedKey(scope, tenantId, clientIp);
        long windowMs = Math.max(1000L, window.toMillis());
        try {
            List<Long> result = redisTemplate.execute(rateLimitScript, List.of(key), String.valueOf(windowMs));
            if (result == null || result.size() < 2) {
                handleOutage(key, maxRequests, windowMs, outagePolicy);
                return;
            }
            long current = result.get(0);
            long ttlMs = Math.max(1000L, result.get(1));
            if (current > maxRequests) {
                long retryAfter = Math.max(1L, (ttlMs + 999L) / 1000L);
                throw CommerceOsException.rateLimited("Search request rate limit exceeded.", retryAfter);
            }
        } catch (DataAccessException ex) {
            log.warn(
                    "Public rate-limiter Redis error [scope={}, tenantId={}]: {}",
                    scope,
                    tenantId,
                    ex.getClass().getSimpleName());
            handleOutage(key, maxRequests, windowMs, outagePolicy);
        }
    }

    /**
     * Resolves the client IP safely from {@link HttpServletRequest#getRemoteAddr()} or, only when
     * {@code trustForwardedHost=true} and {@code remoteAddr} belongs to {@code trustedProxyCidrs},
     * by peeling trusted proxy hops right-to-left across {@code X-Forwarded-For}.
     *
     * <p>Ingress proxies MUST sanitize/overwrite incoming client {@code X-Forwarded-For} headers
     * and append the observed socket address. If any {@code X-Forwarded-For} value is blank or
     * contains an invalid IP literal, or if every hop is a trusted proxy, this falls back safely
     * to {@code remoteAddr}.
     */
    public String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        String remoteAddr = request.getRemoteAddr();
        if (trustForwardedHost && trustedProxyCidrs.matches(remoteAddr)) {
            String forwardedClientIp = extractTrustedForwardedClientIp(request);
            if (forwardedClientIp != null) {
                return forwardedClientIp;
            }
        }
        return (remoteAddr == null || remoteAddr.isBlank()) ? "unknown" : remoteAddr.trim();
    }

    private String extractTrustedForwardedClientIp(HttpServletRequest request) {
        List<String> hops = parseForwardedHops(Collections.list(request.getHeaders("X-Forwarded-For")));
        if (hops.isEmpty()) {
            return null;
        }
        for (int i = hops.size() - 1; i >= 0; i--) {
            String hop = hops.get(i);
            if (!trustedProxyCidrs.matches(hop)) {
                return hop;
            }
        }
        return null;
    }

    private static List<String> parseForwardedHops(List<String> headerValues) {
        if (headerValues.isEmpty()) {
            return List.of();
        }
        List<String> hops = new ArrayList<>();
        for (String header : headerValues) {
            if (header == null || header.isBlank()) {
                return List.of();
            }
            for (String rawHop : header.split(",", -1)) {
                String candidate = rawHop.trim();
                if (!IpCidrMatcher.isValidIpLiteral(candidate)) {
                    return List.of();
                }
                hops.add(candidate);
            }
        }
        return hops;
    }

    public static String buildHashedKey(String scope, UUID tenantId, String clientIp) {
        String normalizedScope = scope.trim().toLowerCase(Locale.ROOT);
        String digest = sha256Hex(normalizedScope + "|" + tenantId + "|" + clientIp);
        return "cos:rl:pub:" + normalizedScope + ":" + tenantId + ":" + digest;
    }

    private void handleOutage(String key, int maxRequests, long windowMs, OutagePolicy outagePolicy) {
        if (outagePolicy == OutagePolicy.FAIL_CLOSED) {
            throw new CommerceOsException(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Search rate limiting service is temporarily unavailable.",
                    List.of(),
                    15L,
                    null);
        }
        long nowMs = System.currentTimeMillis();
        if (localFallback.size() >= MAX_LOCAL_BUCKETS) {
            localFallback.entrySet().removeIf(e -> nowMs >= e.getValue().expiresAtMs());
            if (localFallback.size() >= MAX_LOCAL_BUCKETS) {
                throw CommerceOsException.rateLimited("Search capacity temporarily limited.", 10L);
            }
        }
        LocalBucket bucket = localFallback.compute(key, (k, existing) -> {
            if (existing == null || nowMs >= existing.expiresAtMs()) {
                return new LocalBucket(nowMs + windowMs, new AtomicInteger(1));
            }
            existing.counter().incrementAndGet();
            return existing;
        });
        if (bucket.counter().get() > maxRequests) {
            long retryAfter = Math.max(1L, (bucket.expiresAtMs() - nowMs + 999L) / 1000L);
            throw CommerceOsException.rateLimited("Search request rate limit exceeded.", retryAfter);
        }
    }

    private static String sha256Hex(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record LocalBucket(long expiresAtMs, AtomicInteger counter) {}
}
