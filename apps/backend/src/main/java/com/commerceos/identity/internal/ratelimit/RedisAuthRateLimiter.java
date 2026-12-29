package com.commerceos.identity.internal.ratelimit;

import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.security.TokenDigest;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * Redis-backed atomic fixed-window rate limiter for sensitive authentication endpoints.
 * Enforces audience/tenant isolation, hashed PII-free cache keys, {@code RemoteAddr} client IP
 * isolation by default (ignoring untrusted {@code X-Forwarded-For}), and fail-closed HTTP 503 on
 * Redis outage unless bounded local fallback is explicitly enabled outside production.
 */
@Service
public class RedisAuthRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisAuthRateLimiter.class);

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
    private final AuthProperties properties;
    private final ConcurrentHashMap<String, LocalWindowBucket> localFallback = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public RedisAuthRateLimiter(StringRedisTemplate redisTemplate, AuthProperties properties) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        DefaultRedisScript<List<Long>> script = new DefaultRedisScript<>();
        script.setScriptText(INCR_WITH_TTL_LUA);
        script.setResultType((Class<List<Long>>) (Class<?>) List.class);
        this.rateLimitScript = script;
    }

    public enum Action {
        LOGIN,
        REGISTER,
        SIGNUP,
        SIGNUP_PROVISION,
        PASSWORD_RESET_REQUEST,
        PASSWORD_RESET_COMPLETE,
        VERIFY_EMAIL_RESEND,
        MFA_VERIFY,
        MFA_ENROLL_CONFIRM,
        MFA_STEP_UP,
        MFA_RECOVERY
    }

    public void checkIpLimit(Action action, AuthAudience audience, UUID tenantId, HttpServletRequest request) {
        String ip = resolveClientIp(request);
        int limit = maxIpLimit(action);
        enforce(action, audience, tenantId, "ip", ip, limit);
    }

    public void checkAccountLimit(
            Action action, AuthAudience audience, UUID tenantId, String normalizedAccountIdentifier) {
        int limit = maxAccountLimit(action);
        enforce(action, audience, tenantId, "acct", normalizedAccountIdentifier, limit);
    }

    public String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        if (properties.rateLimit().trustProxyHeaders()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                String[] hops = forwarded.split(",");
                String rightmost = hops[hops.length - 1].trim();
                if (!rightmost.isBlank()) {
                    return rightmost;
                }
            }
        }
        String remoteAddr = request.getRemoteAddr();
        return (remoteAddr == null || remoteAddr.isBlank()) ? "unknown" : remoteAddr;
    }

    private void enforce(
            Action action, AuthAudience audience, UUID tenantId, String dimension, String rawSubject, int maxAttempts) {
        Duration window = properties.rateLimit().window();
        String key = buildHashedKey(action, audience, tenantId, dimension, rawSubject);
        try {
            List<Long> result = redisTemplate.execute(rateLimitScript, List.of(key), String.valueOf(window.toMillis()));
            if (result == null || result.size() < 2) {
                handleBackendUnavailable(key, maxAttempts, window);
                return;
            }
            long currentCount = result.get(0);
            long ttlMs = Math.max(1000L, result.get(1));
            if (currentCount > maxAttempts) {
                long retryAfterSeconds = Math.max(1L, (ttlMs + 999L) / 1000L);
                throw CommerceOsException.rateLimited(
                        "Too many authentication requests. Please retry later.", retryAfterSeconds);
            }
        } catch (DataAccessException ex) {
            log.warn(
                    "Redis rate-limit check failed [action={}, audience={}]: {}",
                    action,
                    audience,
                    ex.getClass().getSimpleName());
            handleBackendUnavailable(key, maxAttempts, window);
        }
    }

    private void handleBackendUnavailable(String key, int maxAttempts, Duration window) {
        if (properties.rateLimit().redisOutagePolicy() == AuthProperties.OutagePolicy.FAIL_CLOSED) {
            throw new CommerceOsException(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Authentication rate-limiting service is temporarily unavailable.",
                    List.of(),
                    30L,
                    null);
        }
        long nowMs = System.currentTimeMillis();
        long windowMs = Math.max(1000L, window.toMillis());
        LocalWindowBucket bucket = localFallback.compute(key, (k, existing) -> {
            if (existing == null || nowMs >= existing.expiresAtMs) {
                return new LocalWindowBucket(nowMs + windowMs, new AtomicInteger(1));
            }
            existing.counter.incrementAndGet();
            return existing;
        });
        if (bucket.counter.get() > maxAttempts) {
            long retryAfter = Math.max(1L, (bucket.expiresAtMs - nowMs + 999L) / 1000L);
            throw CommerceOsException.rateLimited("Too many authentication requests. Please retry later.", retryAfter);
        }
    }

    static String buildHashedKey(
            Action action, AuthAudience audience, UUID tenantId, String dimension, String rawSubject) {
        String tenantPart = tenantId != null ? tenantId.toString() : "global";
        String digest = TokenDigest.sha256Hex(audience.name() + "|" + tenantPart + "|" + dimension + "|" + rawSubject)
                .substring(0, 32);
        return "cos:rl:v1:" + audience.name().toLowerCase(java.util.Locale.ROOT)
                + ":" + action.name().toLowerCase(java.util.Locale.ROOT)
                + ":" + dimension
                + ":" + digest;
    }

    private int maxIpLimit(Action action) {
        AuthProperties.RateLimitProperties cfg = properties.rateLimit();
        return switch (action) {
            case LOGIN, SIGNUP_PROVISION -> cfg.loginMaxPerIp();
            case REGISTER, SIGNUP -> cfg.registerMaxPerIp();
            case PASSWORD_RESET_REQUEST, PASSWORD_RESET_COMPLETE -> cfg.resetMaxPerIp();
            case VERIFY_EMAIL_RESEND -> cfg.verifyResendMaxPerIp();
            case MFA_VERIFY, MFA_ENROLL_CONFIRM, MFA_STEP_UP, MFA_RECOVERY -> cfg.mfaMaxPerIp();
        };
    }

    private int maxAccountLimit(Action action) {
        AuthProperties.RateLimitProperties cfg = properties.rateLimit();
        return switch (action) {
            case LOGIN, SIGNUP, SIGNUP_PROVISION -> cfg.loginMaxPerAccount();
            case PASSWORD_RESET_REQUEST, PASSWORD_RESET_COMPLETE -> cfg.resetMaxPerAccount();
            case VERIFY_EMAIL_RESEND -> cfg.verifyResendMaxPerAccount();
            case MFA_VERIFY, MFA_ENROLL_CONFIRM, MFA_STEP_UP, MFA_RECOVERY -> cfg.mfaMaxPerAccount();
            case REGISTER -> cfg.registerMaxPerIp();
        };
    }

    private record LocalWindowBucket(long expiresAtMs, AtomicInteger counter) {}
}
