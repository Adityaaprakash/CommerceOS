package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.identity.application.AuthDtos;
import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.config.AuthStartupValidator;
import com.commerceos.identity.internal.domain.IdentityPoolModels;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.identity.internal.notification.DefaultAuthEmailDeliveryAdapter;
import com.commerceos.identity.internal.security.EmailNormalizer;
import com.commerceos.identity.internal.security.MfaCryptoService;
import com.commerceos.identity.internal.security.PasswordService;
import com.commerceos.identity.internal.security.TotpService;
import com.commerceos.platformops.internal.notification.LoggingEmailProviderAdapter;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailProviderPort;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.StepUpVerifier;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;

class AuthCryptoAndPolicyUnitTests {

    private static final Logger log = LoggerFactory.getLogger(AuthCryptoAndPolicyUnitTests.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    @Test
    void argon2idParametersEncodeVerifyUpgradeAndBenchmarkLatency() {
        AuthProperties props = defaultTestProperties(randomAesKeyBase64(), randomAesKeyBase64());
        PasswordService service = new PasswordService(props);

        String sample = "Correct-Horse-Battery-Staple-2026-!#";
        // Warmup JIT
        String warmupHash = service.hash(sample);
        assertThat(service.matches(sample, warmupHash)).isTrue();

        long hashTotalNs = 0L;
        long verifyTotalNs = 0L;
        int samples = 6;
        for (int i = 0; i < samples; i++) {
            String candidate = sample + "-" + i;
            long t0 = System.nanoTime();
            String encoded = service.hash(candidate);
            long t1 = System.nanoTime();
            assertThat(encoded).startsWith("$argon2id$v=19$m=19456,t=2,p=1$");
            assertThat(service.matches(candidate, encoded)).isTrue();
            long t2 = System.nanoTime();
            assertThat(service.matches(candidate + "wrong", encoded)).isFalse();
            hashTotalNs += (t1 - t0);
            verifyTotalNs += (t2 - t1);
        }

        String h1 = service.hash(sample);
        String h2 = service.hash(sample);
        assertThat(h1).isNotEqualTo(h2);

        // Long passphrase (72+ chars) with leading/trailing spaces preserved faithfully without truncation.
        String longPass = "  lead space passphrase exceeding 64 chars safely without truncation 998877  ";
        String longHash = service.hash(longPass);
        assertThat(service.matches(longPass, longHash)).isTrue();
        assertThat(service.matches(longPass.trim(), longHash)).isFalse();

        // Lower-cost stored hash triggers transparent upgrade detection.
        AuthProperties weakerProps = new AuthProperties(
                null,
                null,
                null,
                new AuthProperties.PasswordProperties(4096, 1, 1, 16, 32),
                null,
                null,
                null,
                null,
                null);
        String oldHash = new PasswordService(weakerProps).hash(sample);
        assertThat(service.needsUpgrade(oldHash)).isTrue();
        assertThat(service.needsUpgrade(h1)).isFalse();

        double avgHashMs = (hashTotalNs / (double) samples) / 1_000_000.0;
        double avgVerifyMs = (verifyTotalNs / (double) samples) / 1_000_000.0;
        log.info(
                "ARGON2ID_BENCHMARK memoryKb={} iterations={} parallelism={} cores={} avgHashMs={} avgVerifyMs={}",
                props.password().memoryKb(),
                props.password().iterations(),
                props.password().parallelism(),
                Runtime.getRuntime().availableProcessors(),
                String.format(java.util.Locale.ROOT, "%.2f", avgHashMs),
                String.format(java.util.Locale.ROOT, "%.2f", avgVerifyMs));

        // Ensure password rules enforce audience minimums and max bounds without truncation.
        assertThatThrownBy(() -> service.validateNewPassword(AuthAudience.MERCHANT, "short11char", "u@example.com"))
                .isInstanceOf(CommerceOsException.class);
        service.validateNewPassword(AuthAudience.SHOPPER, "shop1234", "u@example.com");
        assertThatThrownBy(() -> service.validateNewPassword(AuthAudience.SHOPPER, "x".repeat(129), "u@example.com"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> service.validateNewPassword(AuthAudience.MERCHANT, "password1234", "u@example.com"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() ->
                        service.validateNewPassword(AuthAudience.MERCHANT, "user@example.com", "user@example.com"))
                .isInstanceOf(CommerceOsException.class);

        // Erased password markers never throw or match any password and never request upgrade.
        String erasedId = java.util.UUID.randomUUID().toString();
        assertThat(service.matches("anything-1234", "!erased!" + erasedId)).isFalse();
        assertThat(service.matches("anything-1234", "$argon2id$erased$" + erasedId))
                .isFalse();
        assertThat(service.needsUpgrade("!erased!" + erasedId)).isFalse();
        assertThat(service.needsUpgrade("$argon2id$erased$" + erasedId)).isFalse();
    }

    @Test
    void emailNormalizationPreservesPlusAndDotsWhileBlockingControlChars() {
        assertThat(EmailNormalizer.normalizeAndValidate("  Alice.Test+Kit1@Example.COM "))
                .isEqualTo("alice.test+kit1@example.com");
        assertThat(EmailNormalizer.normalizeAndValidate("AliceTest@gmail.com"))
                .isNotEqualTo(EmailNormalizer.normalizeAndValidate("alice.test@gmail.com"));
        assertThatThrownBy(() -> EmailNormalizer.normalizeAndValidate("bad\r\n@example.com"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> EmailNormalizer.normalizeAndValidate("a".repeat(65) + "@example.com"))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void mfaAesGcmEncryptionBindsAudienceUserAndFactorViaAad() {
        AuthProperties props = defaultTestProperties(randomAesKeyBase64(), randomAesKeyBase64());
        MfaCryptoService crypto = new MfaCryptoService(props);
        TotpService totp = new TotpService(props);

        UUID userId = UUID.randomUUID();
        UUID factorId = UUID.randomUUID();
        byte[] secret = totp.generateSecretBytes();
        String encrypted1 = crypto.encrypt(AuthAudience.MERCHANT, userId, factorId, secret);
        String encrypted2 = crypto.encrypt(AuthAudience.MERCHANT, userId, factorId, secret);
        assertThat(encrypted1).startsWith("v1:").isNotEqualTo(encrypted2);
        assertThat(crypto.decrypt(AuthAudience.MERCHANT, userId, factorId, encrypted1))
                .isEqualTo(secret);

        assertThatThrownBy(() -> crypto.decrypt(AuthAudience.PLATFORM, userId, factorId, encrypted1))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> crypto.decrypt(AuthAudience.MERCHANT, UUID.randomUUID(), factorId, encrypted1))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> crypto.decrypt(AuthAudience.MERCHANT, userId, UUID.randomUUID(), encrypted1))
                .isInstanceOf(CommerceOsException.class);

        // Wrong AES-256 master key and tampered ciphertext must fail authentication tag verification.
        MfaCryptoService wrongKeyCrypto =
                new MfaCryptoService(defaultTestProperties(randomAesKeyBase64(), randomAesKeyBase64()));
        assertThatThrownBy(() -> wrongKeyCrypto.decrypt(AuthAudience.MERCHANT, userId, factorId, encrypted1))
                .isInstanceOf(CommerceOsException.class);
        String tampered = encrypted1.substring(0, encrypted1.length() - 2) + (encrypted1.endsWith("AA") ? "BB" : "AA");
        assertThatThrownBy(() -> crypto.decrypt(AuthAudience.MERCHANT, userId, factorId, tampered))
                .isInstanceOf(CommerceOsException.class);

        MfaCryptoService missingKeyCrypto = new MfaCryptoService(defaultTestProperties("", ""));
        assertThatThrownBy(() -> missingKeyCrypto.encrypt(AuthAudience.MERCHANT, userId, factorId, secret))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE));
    }

    @Test
    void totpVerificationEnforcesClockDriftBoundsAndMonotonicReplayGuard() {
        AuthProperties props = defaultTestProperties(randomAesKeyBase64(), randomAesKeyBase64());
        TotpService totp = new TotpService(props);
        byte[] secret = totp.generateSecretBytes();

        Instant baseTime = Instant.parse("2026-11-30T10:00:15Z");
        long currentStep = Math.floorDiv(baseTime.getEpochSecond(), TotpService.PERIOD_SECONDS);
        String currentCode = totp.formatCodeForInstant(secret, baseTime);
        String prevStepCode = totp.formatCodeForInstant(secret, baseTime.minusSeconds(30));
        String twoStepsOldCode = totp.formatCodeForInstant(secret, baseTime.minusSeconds(60));

        assertThat(totp.verifyCode(secret, currentCode, baseTime, null)).hasValue(currentStep);
        assertThat(totp.verifyCode(secret, prevStepCode, baseTime, null)).hasValue(currentStep - 1);
        assertThat(totp.verifyCode(secret, twoStepsOldCode, baseTime, null)).isEmpty();
        assertThat(totp.verifyCode(secret, currentCode, baseTime, currentStep)).isEmpty();
        assertThat(totp.verifyCode(secret, prevStepCode, baseTime, currentStep)).isEmpty();

        String uri = totp.buildProvisioningUri("merchant@kitroom.example", secret);
        assertThat(uri).startsWith("otpauth://totp/CommerceOS%3Amerchant%40kitroom.example?secret=");
    }

    @Test
    void stepUpVerifierEnforcesTenMinuteWindowAndAuthenticationStates() {
        Instant base = Instant.parse("2026-11-30T10:00:00Z");
        Clock fixedClock = Clock.fixed(base, ZoneOffset.UTC);
        StepUpVerifier verifier = new StepUpVerifier(fixedClock);

        AuthenticatedActor freshActor = new AuthenticatedActor(
                UUID.randomUUID(),
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                base.minus(Duration.ofMinutes(9)),
                true);
        verifier.requireFreshStepUp(freshActor, AuthAudience.MERCHANT);

        AuthenticatedActor expiredActor = new AuthenticatedActor(
                freshActor.userId(),
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                freshActor.sessionId(),
                base.minus(Duration.ofMinutes(10)),
                true);
        assertThatThrownBy(() -> verifier.requireFreshStepUp(expiredActor, AuthAudience.MERCHANT))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.MFA_STEP_UP_REQUIRED));

        AuthenticatedActor enrollRequired = new AuthenticatedActor(
                freshActor.userId(),
                AuthAudience.PLATFORM,
                AuthSessionState.MFA_ENROLL_REQUIRED,
                null,
                freshActor.sessionId(),
                null,
                false);
        assertThatThrownBy(() -> verifier.requireFreshStepUp(enrollRequired, AuthAudience.PLATFORM))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.MFA_ENROLL_REQUIRED));
    }

    @Test
    void authStartupValidatorFailsClosedInProdAndRejectsSharedAudienceOrigins() {
        AuthProperties sharedOrigins = new AuthProperties(
                randomAesKeyBase64(),
                randomAesKeyBase64(),
                new AuthProperties.CookieProperties(true, "Lax"),
                null,
                null,
                null,
                null,
                null,
                new AuthProperties.TrustedOriginsProperties(
                        List.of("https://same.example"), List.of("https://same.example"), List.of()));
        assertThatThrownBy(() -> new AuthStartupValidator(sharedOrigins, new MockEnvironment()).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);

        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod", "api");
        AuthProperties insecureCookieProd = defaultTestProperties(randomAesKeyBase64(), randomAesKeyBase64(), false);
        assertThatThrownBy(() -> new AuthStartupValidator(insecureCookieProd, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cookie.secure=true");

        AuthProperties missingMfaKeyProd = defaultTestProperties("", randomAesKeyBase64(), true);
        assertThatThrownBy(() -> new AuthStartupValidator(missingMfaKeyProd, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mfa-encryption-key");

        AuthProperties validProd = defaultTestProperties(randomAesKeyBase64(), randomAesKeyBase64(), true);
        new AuthStartupValidator(validProd, prodEnv).afterPropertiesSet();

        // Short/malformed keys, missing CSRF key, non-FAIL_CLOSED outage policy, empty origins, and weak Argon2id fail
        // closed without printing secrets.
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
        assertThatThrownBy(() -> new AuthStartupValidator(
                                defaultTestProperties(shortKey, randomAesKeyBase64(), true), prodEnv)
                        .afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain(shortKey));

        String badB64 = "not-valid-base64!!!";
        assertThatThrownBy(() -> new AuthStartupValidator(
                                defaultTestProperties(badB64, randomAesKeyBase64(), true), prodEnv)
                        .afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain(badB64));

        assertThatThrownBy(
                        () -> new AuthStartupValidator(defaultTestProperties(randomAesKeyBase64(), "", true), prodEnv)
                                .afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("csrf-hmac-key");

        AuthProperties fallbackInProd = new AuthProperties(
                randomAesKeyBase64(),
                randomAesKeyBase64(),
                new AuthProperties.CookieProperties(true, "Lax"),
                null,
                null,
                null,
                null,
                new AuthProperties.RateLimitProperties(
                        AuthProperties.OutagePolicy.LOCAL_BOUNDED_FALLBACK,
                        false,
                        Duration.ofMinutes(15),
                        20,
                        5,
                        10,
                        10,
                        3,
                        10,
                        3,
                        15,
                        5),
                new AuthProperties.TrustedOriginsProperties(
                        List.of("https://app.commerceos.example"),
                        List.of("https://admin.commerceos.example"),
                        List.of()));
        assertThatThrownBy(() -> new AuthStartupValidator(fallbackInProd, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("FAIL_CLOSED");

        AuthProperties weakArgonInProd = new AuthProperties(
                randomAesKeyBase64(),
                randomAesKeyBase64(),
                new AuthProperties.CookieProperties(true, "Lax"),
                new AuthProperties.PasswordProperties(8192, 1, 1, 16, 32),
                null,
                null,
                null,
                null,
                new AuthProperties.TrustedOriginsProperties(
                        List.of("https://app.commerceos.example"),
                        List.of("https://admin.commerceos.example"),
                        List.of()));
        assertThatThrownBy(() -> new AuthStartupValidator(weakArgonInProd, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Argon2id");
    }

    @Test
    void devEmailAdapterAndProdDeliveryFailClosedAndSecretToStringsAreRedacted() {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod", "api");
        assertThatThrownBy(() -> new LoggingEmailProviderAdapter(Clock.systemUTC(), prodEnv))
                .isInstanceOf(IllegalStateException.class);

        EmailProviderPort noopResult = req -> new EmailDispatchResult("id", "noop", Instant.now(), false);
        ObjectProvider<EmailProviderPort> provider = new ObjectProvider<>() {
            @Override
            public EmailProviderPort getObject(Object... args) {
                return noopResult;
            }

            @Override
            public EmailProviderPort getIfAvailable() {
                return noopResult;
            }

            @Override
            public EmailProviderPort getIfUnique() {
                return noopResult;
            }
        };
        DefaultAuthEmailDeliveryAdapter prodAdapter = new DefaultAuthEmailDeliveryAdapter(provider, prodEnv);
        AuthEmailDeliveryPort.AuthEmailMessage msg = new AuthEmailDeliveryPort.AuthEmailMessage(
                AuthEmailDeliveryPort.Template.RESET_PASSWORD,
                AuthAudience.MERCHANT,
                null,
                UUID.randomUUID(),
                "owner@kitroom.example",
                "https://app.commerceos.example/auth/reset?token=RAW_SECRET_TOKEN_XYZ",
                "RAW_SECRET_TOKEN_XYZ",
                Instant.now().plusSeconds(300),
                "trace-1");
        assertThat(msg.toString()).doesNotContain("RAW_SECRET_TOKEN_XYZ");
        assertThatThrownBy(() -> prodAdapter.dispatchAuthEmail(msg))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE));

        assertThat(new AuthDtos.LoginRequest("u@x.test", "SecretPass!123").toString())
                .doesNotContain("SecretPass!123");
        assertThat(new AuthDtos.PasswordResetRequest("RawResetTok!999", "NewSecret!123").toString())
                .doesNotContain("RawResetTok!999")
                .doesNotContain("NewSecret!123");
        assertThat(new AuthDtos.MfaEnrollResponse("JBSWY3DPEHPK3PXP", "otpauth://secret", "CommerceOS", Instant.now())
                        .toString())
                .doesNotContain("JBSWY3DPEHPK3PXP")
                .doesNotContain("otpauth://secret");
        assertThat(new IdentityPoolModels.IdentityAccount(
                                UUID.randomUUID(),
                                AuthAudience.MERCHANT,
                                null,
                                "u@x.test",
                                "$argon2id$secret",
                                "Owner",
                                IdentityPoolModels.IdentityStatus.ACTIVE,
                                Instant.now(),
                                Instant.now(),
                                1L,
                                true,
                                false)
                        .toString())
                .doesNotContain("$argon2id$secret");
    }

    private static AuthProperties defaultTestProperties(String mfaKey, String csrfKey) {
        return defaultTestProperties(mfaKey, csrfKey, true);
    }

    private static AuthProperties defaultTestProperties(String mfaKey, String csrfKey, boolean secureCookie) {
        return new AuthProperties(
                mfaKey,
                csrfKey,
                new AuthProperties.CookieProperties(secureCookie, "Lax"),
                null,
                null,
                null,
                null,
                null,
                new AuthProperties.TrustedOriginsProperties(
                        List.of("https://app.commerceos.example"),
                        List.of("https://admin.commerceos.example"),
                        List.of("https://shop.commerceos.example")));
    }

    private static String randomAesKeyBase64() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
