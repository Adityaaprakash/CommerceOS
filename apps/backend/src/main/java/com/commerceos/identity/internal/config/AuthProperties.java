package com.commerceos.identity.internal.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed configuration contract for audience-isolated authentication, sessions, MFA,
 * CSRF, rate limits, and trusted origins.
 */
@ConfigurationProperties(prefix = "commerceos.auth")
public record AuthProperties(
        String mfaEncryptionKey,
        String csrfHmacKey,
        CookieProperties cookie,
        PasswordProperties password,
        SessionProperties sessions,
        TokenProperties tokens,
        TotpProperties totp,
        RateLimitProperties rateLimit,
        TrustedOriginsProperties trustedOrigins) {

    public AuthProperties {
        cookie = cookie != null ? cookie : new CookieProperties(true, "Lax");
        password = password != null ? password : new PasswordProperties(19456, 2, 1, 16, 32);
        sessions = sessions != null
                ? sessions
                : new SessionProperties(
                        Duration.ofHours(24),
                        Duration.ofDays(30),
                        Duration.ofMinutes(30),
                        Duration.ofHours(12),
                        Duration.ofMinutes(15),
                        Duration.ofHours(8),
                        Duration.ofMinutes(10),
                        Duration.ofMinutes(10),
                        Duration.ofSeconds(60));
        tokens = tokens != null
                ? tokens
                : new TokenProperties(Duration.ofHours(24), Duration.ofMinutes(20), Duration.ofMinutes(10));
        totp = totp != null ? totp : new TotpProperties("CommerceOS", 1, 8);
        rateLimit = rateLimit != null
                ? rateLimit
                : new RateLimitProperties(
                        OutagePolicy.FAIL_CLOSED, false, Duration.ofMinutes(15), 20, 5, 10, 10, 3, 10, 3, 15, 5);
        trustedOrigins =
                trustedOrigins != null ? trustedOrigins : new TrustedOriginsProperties(List.of(), List.of(), List.of());
    }

    public enum OutagePolicy {
        FAIL_CLOSED,
        LOCAL_BOUNDED_FALLBACK
    }

    public record CookieProperties(boolean secure, String sameSite) {
        public CookieProperties {
            sameSite = (sameSite == null || sameSite.isBlank()) ? "Lax" : sameSite;
        }
    }

    public record PasswordProperties(int memoryKb, int iterations, int parallelism, int saltLength, int hashLength) {}

    public record SessionProperties(
            Duration shopperIdleTtl,
            Duration shopperAbsoluteTtl,
            Duration merchantIdleTtl,
            Duration merchantAbsoluteTtl,
            Duration platformIdleTtl,
            Duration platformAbsoluteTtl,
            Duration mfaChallengeTtl,
            Duration stepUpFreshnessWindow,
            Duration lastSeenWriteInterval) {}

    public record TokenProperties(Duration verifyEmailTtl, Duration passwordResetTtl, Duration mfaEnrollmentTtl) {}

    public record TotpProperties(String issuer, int allowedDriftSteps, int recoveryCodeCount) {}

    public record RateLimitProperties(
            OutagePolicy redisOutagePolicy,
            boolean trustProxyHeaders,
            Duration window,
            int loginMaxPerIp,
            int loginMaxPerAccount,
            int registerMaxPerIp,
            int resetMaxPerIp,
            int resetMaxPerAccount,
            int verifyResendMaxPerIp,
            int verifyResendMaxPerAccount,
            int mfaMaxPerIp,
            int mfaMaxPerAccount) {}

    public record TrustedOriginsProperties(List<String> merchant, List<String> platform, List<String> shopper) {
        public TrustedOriginsProperties {
            merchant = merchant == null ? List.of() : List.copyOf(merchant);
            platform = platform == null ? List.of() : List.copyOf(platform);
            shopper = shopper == null ? List.of() : List.copyOf(shopper);
        }
    }
}
