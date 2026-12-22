package com.commerceos.orders.application;

import com.commerceos.orders.internal.persistence.OrderCursorCodec;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis-backed ephemeral store for keyed (HMAC-SHA256) guest order tracking OTP challenges, resend
 * cooldowns, and short-lived verified guest tracking grants without mutating checkout DB access
 * hashes.
 *
 * <p>The six-digit OTP is never stored in plaintext or as an unkeyed digest: the stored verifier is
 * {@code HMAC-SHA256(server-secret, domain|tenant|order|email|otp)} so exposed Redis contents cannot
 * be brute-forced offline without the server-managed secret. Verification, attempt accounting and
 * single-use consumption execute inside one atomic Redis script, so concurrent callers cannot exceed
 * the attempt limit or consume the same challenge twice.
 */
@Component
public class GuestTrackingGrantStore {

    private static final Duration OTP_TTL = Duration.ofMinutes(10);
    private static final Duration RESEND_COOLDOWN = Duration.ofSeconds(60);
    public static final Duration TRACKING_GRANT_TTL = Duration.ofMinutes(30);
    static final int MAX_OTP_ATTEMPTS = 5;
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Atomically verifies, counts attempts and consumes. Returns 1 only for the single winning
     * caller presenting the correct verifier; every other outcome returns 0 and invalidates the
     * challenge once the attempt limit is reached.
     */
    private static final DefaultRedisScript<Long> VERIFY_SCRIPT = new DefaultRedisScript<>("""
            local v = redis.call('GET', KEYS[1])
            if not v then return 0 end
            local sep = string.find(v, ':', 1, true)
            if not sep then redis.call('DEL', KEYS[1]) return 0 end
            local stored = string.sub(v, 1, sep - 1)
            local attempts = tonumber(string.sub(v, sep + 1))
            local maxAttempts = tonumber(ARGV[2])
            if (not attempts) or attempts >= maxAttempts then
              redis.call('DEL', KEYS[1])
              return 0
            end
            if stored == ARGV[1] then
              redis.call('DEL', KEYS[1])
              return 1
            end
            attempts = attempts + 1
            if attempts >= maxAttempts then
              redis.call('DEL', KEYS[1])
            else
              redis.call('SET', KEYS[1], stored .. ':' .. attempts, 'KEEPTTL')
            end
            return 0
            """, Long.class);

    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final OrderCursorCodec keyedCodec;

    public GuestTrackingGrantStore(ObjectProvider<StringRedisTemplate> redisProvider, OrderCursorCodec keyedCodec) {
        this.redisProvider = Objects.requireNonNull(redisProvider, "redisProvider must not be null");
        this.keyedCodec = Objects.requireNonNull(keyedCodec, "keyedCodec must not be null");
    }

    public String generateSixDigitOtp() {
        int code = RANDOM.nextInt(1_000_000);
        return String.format(java.util.Locale.ROOT, "%06d", code);
    }

    public boolean tryAcquireCooldown(UUID tenantId, UUID orderId) {
        StringRedisTemplate redis = requireRedis();
        Boolean acquired = redis.opsForValue().setIfAbsent(cooldownKey(tenantId, orderId), "1", RESEND_COOLDOWN);
        return Boolean.TRUE.equals(acquired);
    }

    public void storeOtpChallenge(UUID tenantId, UUID orderId, String normalizedEmail, String rawOtp) {
        StringRedisTemplate redis = requireRedis();
        String verifier = hashChallenge(tenantId, orderId, normalizedEmail, rawOtp);
        redis.opsForValue().set(otpKey(tenantId, orderId), verifier + ":0", OTP_TTL);
    }

    public boolean verifyAndConsumeOtp(UUID tenantId, UUID orderId, String normalizedEmail, String rawOtp) {
        StringRedisTemplate redis = requireRedis();
        String candidate = hashChallenge(tenantId, orderId, normalizedEmail, rawOtp);
        Long result = redis.execute(
                VERIFY_SCRIPT, List.of(otpKey(tenantId, orderId)), candidate, Integer.toString(MAX_OTP_ATTEMPTS));
        return Long.valueOf(1L).equals(result);
    }

    public String issueTrackingGrant(UUID tenantId, UUID orderId) {
        StringRedisTemplate redis = requireRedis();
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = HEX.formatHex(raw);
        redis.opsForValue().set(grantKey(token), tenantId + ":" + orderId, TRACKING_GRANT_TTL);
        return token;
    }

    public boolean matchesTrackingGrant(UUID tenantId, UUID orderId, String rawToken) {
        if (tenantId == null
                || orderId == null
                || rawToken == null
                || !HEX64.matcher(rawToken).matches()) {
            return false;
        }
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            return false;
        }
        String val = redis.opsForValue().get(grantKey(rawToken));
        return (tenantId + ":" + orderId).equals(val);
    }

    /** Keyed, domain-separated, tenant/order/email-bound OTP verifier (HMAC-SHA256 hex). */
    public String hashChallenge(UUID tenantId, UUID orderId, String normalizedEmail, String rawOtp) {
        return keyedCodec.hmacGuestHex(
                "guest-track-otp-v2|" + tenantId + "|" + orderId + "|" + normalizedEmail + "|" + rawOtp);
    }

    public static String otpKey(UUID tenantId, UUID orderId) {
        return "cos:track:otp:" + tenantId + ":" + orderId;
    }

    private static String cooldownKey(UUID tenantId, UUID orderId) {
        return "cos:track:cd:" + tenantId + ":" + orderId;
    }

    private static String grantKey(String rawToken) {
        return "cos:track:grant:" + sha256Hex(rawToken);
    }

    private StringRedisTemplate requireRedis() {
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.INTERNAL_ERROR, "Guest tracking service is temporarily unavailable.");
        }
        return redis;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
