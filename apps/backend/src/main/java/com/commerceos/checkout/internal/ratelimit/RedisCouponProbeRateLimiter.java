package com.commerceos.checkout.internal.ratelimit;

import com.commerceos.checkout.internal.config.CheckoutProperties;
import com.commerceos.checkout.internal.config.CheckoutProperties.CouponProbeRateLimitProperties;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.security.IpCidrMatcher;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Tenant-scoped, Redis-backed coupon validation probe rate limiter protecting against code
 * guessing and metadata enumeration while avoiding Redis as capacity authority.
 */
@Component
public class RedisCouponProbeRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisCouponProbeRateLimiter.class);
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
    private final CouponProbeRateLimitProperties properties;
    private final boolean trustForwardedHost;
    private final IpCidrMatcher trustedProxyCidrs;
    private final MeterRegistry meterRegistry;
    private final ConcurrentHashMap<String, LocalBucket> localFallback = new ConcurrentHashMap<>();

    @Autowired
    @SuppressWarnings("unchecked")
    public RedisCouponProbeRateLimiter(
            StringRedisTemplate redisTemplate,
            CheckoutProperties checkoutProperties,
            @Value("${commerceos.tenancy.trust-forwarded-host:false}") boolean trustForwardedHost,
            @Value("${commerceos.tenancy.trusted-proxy-cidrs:}") List<String> trustedProxyCidrs,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.properties = Objects.requireNonNull(checkoutProperties, "checkoutProperties must not be null")
                .couponProbeRateLimit();
        this.trustForwardedHost = trustForwardedHost;
        this.trustedProxyCidrs = IpCidrMatcher.parse(trustedProxyCidrs);
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        DefaultRedisScript<List<Long>> script = new DefaultRedisScript<>();
        script.setScriptText(INCR_WITH_TTL_LUA);
        script.setResultType((Class<List<Long>>) (Class<?>) List.class);
        this.rateLimitScript = script;
    }

    public void checkProbeLimit(UUID tenantId, String actorSubject, HttpServletRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        String subject = resolveTrustedSubject(actorSubject, request);
        enforceKey(tenantId, subject, properties.maxRequestsPerActor(), properties.window(), properties.outagePolicy());
    }

    private void enforceKey(
            UUID tenantId, String subject, int maxRequests, Duration window, OutagePolicy outagePolicy) {
        String key = buildHashedKey(tenantId, subject);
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
                recordRejectedMetric();
                throw CommerceOsException.rateLimited(
                        "Too many coupon validation attempts. Please retry later.", retryAfter);
            }
        } catch (DataAccessException ex) {
            log.warn(
                    "Coupon probe rate-limiter Redis error [tenantId={}]: {}",
                    tenantId,
                    ex.getClass().getSimpleName());
            handleOutage(key, maxRequests, windowMs, outagePolicy);
        }
    }

    private void handleOutage(String key, int maxRequests, long windowMs, OutagePolicy outagePolicy) {
        if (outagePolicy == OutagePolicy.FAIL_CLOSED) {
            recordRejectedMetric();
            throw new CommerceOsException(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Promotion rate-limiting service is temporarily unavailable.",
                    List.of(),
                    30L,
                    null);
        }
        long nowMs = System.currentTimeMillis();
        if (localFallback.size() >= MAX_LOCAL_BUCKETS) {
            localFallback.entrySet().removeIf(e -> nowMs >= e.getValue().expiresAtMs);
        }
        LocalBucket bucket = localFallback.compute(key, (k, existing) -> {
            if (existing == null || nowMs >= existing.expiresAtMs) {
                return new LocalBucket(nowMs + windowMs, new AtomicInteger(1));
            }
            existing.count.incrementAndGet();
            return existing;
        });
        if (bucket.count.get() > maxRequests) {
            long retryAfter = Math.max(1L, (bucket.expiresAtMs - nowMs + 999L) / 1000L);
            recordRejectedMetric();
            throw CommerceOsException.rateLimited(
                    "Too many coupon validation attempts. Please retry later.", retryAfter);
        }
    }

    private String resolveTrustedSubject(String actorSubject, HttpServletRequest request) {
        String ip = resolveClientIp(request);
        if (actorSubject != null && !actorSubject.isBlank()) {
            return "actor:" + actorSubject.trim() + "|ip:" + ip;
        }
        return "ip:" + ip;
    }

    private String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "internal";
        }
        String remoteAddr = request.getRemoteAddr();
        String fallbackIp = (remoteAddr == null || remoteAddr.isBlank()) ? "unknown" : remoteAddr.trim();
        if (!trustForwardedHost || trustedProxyCidrs.isEmpty() || !trustedProxyCidrs.matches(fallbackIp)) {
            return fallbackIp;
        }
        String rawHeader = request.getHeader("X-Forwarded-For");
        if (rawHeader == null || rawHeader.isBlank()) {
            return fallbackIp;
        }
        List<String> hops = parseValidIpHops(rawHeader);
        if (hops.isEmpty()) {
            return fallbackIp;
        }
        for (int i = hops.size() - 1; i >= 0; i--) {
            String hop = hops.get(i);
            if (!trustedProxyCidrs.matches(hop)) {
                return hop;
            }
        }
        return fallbackIp;
    }

    private static List<String> parseValidIpHops(String rawHeader) {
        String[] parts = rawHeader.split(",");
        List<String> hops = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty() || !IpCidrMatcher.isValidIpLiteral(trimmed)) {
                return List.of();
            }
            hops.add(trimmed);
        }
        return hops;
    }

    static String buildHashedKey(UUID tenantId, String subject) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(("coupon-probe|" + tenantId + "|" + subject).getBytes(StandardCharsets.UTF_8));
            return "cos:rl:v1:coupon_probe:" + HEX.formatHex(hash).substring(0, 32);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void recordRejectedMetric() {
        if (meterRegistry != null) {
            meterRegistry.counter("commerceos.checkout.coupon.probe.rejected").increment();
        }
    }

    private record LocalBucket(long expiresAtMs, AtomicInteger count) {}
}
