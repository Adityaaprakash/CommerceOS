package com.commerceos.orders.application;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis-backed ephemeral store for hashed guest order tracking OTP challenges, resend cooldowns,
 * and short-lived verified guest tracking grants without mutating checkout DB access hashes.
 */
@Component
public class GuestTrackingGrantStore {

    private static final Duration OTP_TTL = Duration.ofMinutes(10);
    private static final Duration RESEND_COOLDOWN = Duration.ofSeconds(60);
    public static final Duration TRACKING_GRANT_TTL = Duration.ofMinutes(30);
    private static final int MAX_OTP_ATTEMPTS = 5;
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ObjectProvider<StringRedisTemplate> redisProvider;

    public GuestTrackingGrantStore(ObjectProvider<StringRedisTemplate> redisProvider) {
        this.redisProvider = Objects.requireNonNull(redisProvider, "redisProvider must not be null");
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
        String hash = hashChallenge(tenantId, orderId, normalizedEmail, rawOtp);
        redis.opsForValue().set(otpKey(tenantId, orderId), hash + ":0", OTP_TTL);
    }

    public boolean verifyAndConsumeOtp(UUID tenantId, UUID orderId, String normalizedEmail, String rawOtp) {
        StringRedisTemplate redis = requireRedis();
        String key = otpKey(tenantId, orderId);
        String stored = redis.opsForValue().get(key);
        if (stored == null || stored.isBlank()) {
            return false;
        }
        int sep = stored.indexOf(':');
        if (sep <= 0 || sep >= stored.length() - 1) {
            redis.delete(key);
            return false;
        }
        String storedHash = stored.substring(0, sep);
        int attempts;
        try {
            attempts = Integer.parseInt(stored.substring(sep + 1));
        } catch (NumberFormatException ex) {
            redis.delete(key);
            return false;
        }
        if (attempts >= MAX_OTP_ATTEMPTS) {
            redis.delete(key);
            return false;
        }
        String candidateHash = hashChallenge(tenantId, orderId, normalizedEmail, rawOtp);
        boolean matched = MessageDigest.isEqual(
                storedHash.getBytes(StandardCharsets.UTF_8), candidateHash.getBytes(StandardCharsets.UTF_8));
        if (matched) {
            // Single-use atomic consume (delete returns true only for the winning concurrent caller).
            return Boolean.TRUE.equals(redis.delete(key));
        }
        int nextAttempts = attempts + 1;
        if (nextAttempts >= MAX_OTP_ATTEMPTS) {
            redis.delete(key);
        } else {
            Long remainingSeconds = redis.getExpire(key);
            Duration ttl = remainingSeconds != null && remainingSeconds > 1L
                    ? Duration.ofSeconds(remainingSeconds)
                    : Duration.ofMinutes(1);
            redis.opsForValue().set(key, storedHash + ":" + nextAttempts, ttl);
        }
        return false;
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

    public static String hashChallenge(UUID tenantId, UUID orderId, String normalizedEmail, String rawOtp) {
        return sha256Hex("guest-track-otp|" + tenantId + "|" + orderId + "|" + normalizedEmail + "|" + rawOtp);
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
