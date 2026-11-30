package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.HostnameNormalizer;
import com.commerceos.tenancy.application.SubdomainPolicy;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.config.TenancyStartupValidator;
import com.commerceos.tenancy.internal.security.CidrMatcher;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class TenancyPolicyAndHmacUnitTests {

    @Test
    void hostnameNormalizerValidatesDnsAndRejectsSpoofedOrMalformedInputs() {
        assertThat(HostnameNormalizer.normalizeDomainName("  SHOP.Kitroom.COM  "))
                .isEqualTo("shop.kitroom.com");
        assertThat(HostnameNormalizer.normalizeDomainName("café.example.com")).isEqualTo("xn--caf-dma.example.com");

        HostnameNormalizer.NormalizedHostPort withPort =
                HostnameNormalizer.normalizeRequestHostHeader("kitroom.commerceos.local:8443");
        assertThat(withPort.host()).isEqualTo("kitroom.commerceos.local");
        assertThat(withPort.port()).isEqualTo(8443);

        List<String> rejectedDomains = List.of(
                "",
                "   ",
                "localhost",
                "127.0.0.1",
                "[::1]",
                "https://kitroom.example.com",
                "kitroom.example.com/path",
                "kitroom.example.com?a=1",
                "kitroom.example.com#frag",
                "user@kitroom.example.com",
                "a.example.com, b.example.com",
                "*.kitroom.example.com",
                "kitroom..example.com",
                ".kitroom.example.com",
                "kitroom.example.com.",
                "-bad.example.com",
                "bad-.example.com",
                "kitroom.123",
                "kitroom.example.com:8080",
                "bad\rhost.example.com");
        for (String bad : rejectedDomains) {
            assertThatThrownBy(() -> HostnameNormalizer.normalizeDomainName(bad))
                    .as("Expected rejection for host [%s]", bad)
                    .isInstanceOf(CommerceOsException.class);
        }
    }

    @Test
    void subdomainPolicyRejectsReservedAndInvalidSlugs() {
        assertThat(SubdomainPolicy.normalizeAndValidateSlug("  Kitroom-01 ", Set.of()))
                .isEqualTo("kitroom-01");
        for (String reserved : List.of("www", "api", "admin", "merchant", "platform", "internal", "storefront")) {
            assertThatThrownBy(() -> SubdomainPolicy.normalizeAndValidateSlug(reserved, Set.of()))
                    .isInstanceOf(CommerceOsException.class);
        }
        assertThatThrownBy(() -> SubdomainPolicy.normalizeAndValidateSlug("custom-res", Set.of("custom-res")))
                .isInstanceOf(CommerceOsException.class);
        for (String invalid : List.of("ab", "-abc", "abc-", "ab--cd", "xn--puny", "bad_slug", "a".repeat(64))) {
            assertThatThrownBy(() -> SubdomainPolicy.normalizeAndValidateSlug(invalid, Set.of()))
                    .isInstanceOf(CommerceOsException.class);
        }
    }

    @Test
    void internalHmacSignatureVerifierEnforcesPathMethodHostTimestampAndSecret() {
        String secret = randomBase64Secret();
        Instant fixedNow = Instant.parse("2026-11-30T10:00:00Z");
        Clock fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC);
        TenancyProperties props = new TenancyProperties(
                "commerceos.test",
                secret,
                "ctrl-token-long-enough-123456789012",
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of(),
                false,
                true,
                false,
                List.of());
        InternalHostSignatureVerifier verifier = new InternalHostSignatureVerifier(props, fixedClock);

        long ts = fixedNow.getEpochSecond();
        String sig = InternalHostSignatureVerifier.signHex(
                secret, "POST", "/api/v1/auth/login", ts, "Kitroom.commerceos.test");

        assertThat(verifier.verify("POST", "/api/v1/auth/login", "kitroom.commerceos.test", Long.toString(ts), sig))
                .isTrue();
        assertThat(verifier.verify("GET", "/api/v1/auth/login", "kitroom.commerceos.test", Long.toString(ts), sig))
                .isFalse();
        assertThat(verifier.verify("POST", "/api/v1/auth/csrf", "kitroom.commerceos.test", Long.toString(ts), sig))
                .isFalse();
        assertThat(verifier.verify("POST", "/api/v1/auth/login", "other.commerceos.test", Long.toString(ts), sig))
                .isFalse();

        // Expired past TTL fails closed.
        long staleTs = fixedNow.minusSeconds(121).getEpochSecond();
        String staleSig = InternalHostSignatureVerifier.signHex(
                secret, "GET", "/api/v1/auth/csrf", staleTs, "kitroom.commerceos.test");
        assertThat(verifier.verify(
                        "GET", "/api/v1/auth/csrf", "kitroom.commerceos.test", Long.toString(staleTs), staleSig))
                .isFalse();

        // Future skew beyond +30s fails closed.
        long futureTs = fixedNow.plusSeconds(31).getEpochSecond();
        String futureSig = InternalHostSignatureVerifier.signHex(
                secret, "GET", "/api/v1/auth/csrf", futureTs, "kitroom.commerceos.test");
        assertThat(verifier.verify(
                        "GET", "/api/v1/auth/csrf", "kitroom.commerceos.test", Long.toString(futureTs), futureSig))
                .isFalse();

        // Blank secret fails closed.
        TenancyProperties noSecret = new TenancyProperties(
                "commerceos.test",
                "",
                "",
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of(),
                false,
                true,
                false,
                List.of());
        assertThat(new InternalHostSignatureVerifier(noSecret, fixedClock)
                        .verify("POST", "/api/v1/auth/login", "kitroom.commerceos.test", Long.toString(ts), sig))
                .isFalse();
    }

    @Test
    void cidrMatcherAndStartupValidatorFailClosedOnUnsafeConfigurations() {
        CidrMatcher matcher = CidrMatcher.parse(List.of("10.20.0.0/16", "::1/128"));
        assertThat(matcher.matches("10.20.4.55")).isTrue();
        assertThat(matcher.matches("10.21.4.55")).isFalse();
        assertThat(matcher.matches("0:0:0:0:0:0:0:1")).isTrue();
        assertThat(matcher.matches("not-an-ip")).isFalse();

        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("api", "prod");

        TenancyProperties validProd = new TenancyProperties(
                "commerceos.com",
                randomBase64Secret(),
                "internal-ctrl-secret-at-least-32-characters-long",
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of("127.0.0.1/32"),
                false,
                true,
                false,
                List.of(),
                "https://merchant.commerceos.com",
                Duration.ofHours(72));
        new TenancyStartupValidator(validProd, prodEnv).afterPropertiesSet();

        TenancyProperties insecurePortalOriginInProd = new TenancyProperties(
                "commerceos.com",
                validProd.internalHmacSecret(),
                validProd.internalControlToken(),
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of("127.0.0.1/32"),
                false,
                true,
                false,
                List.of(),
                "http://merchant.commerceos.com",
                Duration.ofHours(72));
        assertThatThrownBy(() -> new TenancyStartupValidator(insecurePortalOriginInProd, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);

        TenancyProperties missingHmac = new TenancyProperties(
                "commerceos.com",
                "",
                validProd.internalControlToken(),
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of(),
                false,
                true,
                false,
                List.of());
        assertThatThrownBy(() -> new TenancyStartupValidator(missingHmac, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);

        TenancyProperties unsafeDemoInProd = new TenancyProperties(
                "commerceos.com",
                randomBase64Secret(),
                validProd.internalControlToken(),
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of(),
                false,
                true,
                true,
                List.of());
        assertThatThrownBy(() -> new TenancyStartupValidator(unsafeDemoInProd, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);

        TenancyProperties trustForwardedWithoutCidrs = new TenancyProperties(
                "commerceos.local",
                "",
                "",
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                true,
                List.of(),
                List.of(),
                false,
                false,
                false,
                List.of());
        MockEnvironment localEnv = new MockEnvironment();
        localEnv.setActiveProfiles("local");
        assertThatThrownBy(() -> new TenancyStartupValidator(trustForwardedWithoutCidrs, localEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);
    }

    private static String randomBase64Secret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
