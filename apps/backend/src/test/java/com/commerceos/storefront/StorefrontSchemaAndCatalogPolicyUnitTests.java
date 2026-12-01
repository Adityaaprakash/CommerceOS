package com.commerceos.storefront;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.catalog.domain.CategoryInputPolicy;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec.DecodedTypedCursor;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.internal.ratelimit.RedisPublicRateLimiter;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.security.IpCidrMatcher;
import com.commerceos.storefront.domain.PageSection;
import com.commerceos.storefront.domain.PageSectionType;
import com.commerceos.storefront.domain.PageSeo;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.domain.ThemeFooterConfig;
import com.commerceos.storefront.domain.ThemeNavItem;
import com.commerceos.storefront.domain.ThemeSettings;
import com.commerceos.storefront.internal.config.StorefrontProperties;
import com.commerceos.storefront.internal.config.StorefrontStartupValidator;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

class StorefrontSchemaAndCatalogPolicyUnitTests {

    @Test
    void schemaPolicyValidatesStrictPresetsAndRejectsCssScriptInjectionAndUnsafeUrls() {
        ThemeSettings validSettings = StorefrontSchemaPolicy.validateThemeSettings(new ThemeSettings(
                "Nordic Craft Studio",
                "#1e293b",
                "#ffffff",
                "geist",
                "editorial",
                List.of(new ThemeNavItem("All Goods", "/products")),
                new ThemeFooterConfig("Crafted for everyday utility.", true)));
        assertThat(validSettings.accentColor()).isEqualTo("#1E293B");
        assertThat(validSettings.fontPreset()).isEqualTo("GEIST");
        assertThat(StorefrontSchemaPolicy.normalizePresetCode("editorial_default"))
                .isEqualTo("EDITORIAL_DEFAULT");

        assertThatThrownBy(() -> StorefrontSchemaPolicy.normalizePresetCode("RAW_CSS_OVERRIDE"))
                .isInstanceOf(CommerceOsException.class);

        // Unsafe URLs (javascript:, external redirect, protocol-relative //)
        for (String badHref : List.of("javascript:alert(1)", "//evil.example/phish", "https://external.example")) {
            ThemeSettings badNav = new ThemeSettings(
                    "Brand",
                    "#171717",
                    "#FFFFFF",
                    "GEIST",
                    "EDITORIAL",
                    List.of(new ThemeNavItem("Click", badHref)),
                    new ThemeFooterConfig("Footer", true));
            assertThatThrownBy(() -> StorefrontSchemaPolicy.validateThemeSettings(badNav))
                    .isInstanceOf(CommerceOsException.class);
        }

        // Script/XSS markup and BiDi chars
        for (String badText :
                List.of("<script>alert(1)</script>", "Hello <img onerror=alert(1)>", "rtl\u202Eoverride")) {
            assertThatThrownBy(() -> StorefrontSchemaPolicy.validateSectionProps(
                            PageSectionType.ANNOUNCEMENT, Map.of("text", badText)))
                    .isInstanceOf(CommerceOsException.class);
        }

        // Unknown raw CSS/HTML prop rejected
        assertThatThrownBy(() -> StorefrontSchemaPolicy.validateSectionProps(
                        PageSectionType.HERO, Map.of("heading", "Welcome", "customCss", "body{display:none}")))
                .isInstanceOf(CommerceOsException.class);

        // Bounded maxItems and section count enforced
        assertThatThrownBy(() -> StorefrontSchemaPolicy.validateSectionProps(
                        PageSectionType.NEW_ARRIVALS, Map.of("heading", "Fresh", "maxItems", 99)))
                .isInstanceOf(CommerceOsException.class);

        assertThatThrownBy(() -> StorefrontSchemaPolicy.validateSeo(new PageSeo("Title", "x".repeat(400))))
                .isInstanceOf(CommerceOsException.class);

        UUID tid = UUID.randomUUID();
        UUID pageId = UUID.randomUUID();
        List<PageSection> tooMany = new ArrayList<>();
        for (int i = 0; i < StorefrontSchemaPolicy.MAX_SECTIONS_PER_PAGE + 1; i++) {
            tooMany.add(new PageSection(
                    UUID.randomUUID(),
                    tid,
                    pageId,
                    PageSectionType.FOOTER,
                    i,
                    Map.of("copyright", "Demo"),
                    1,
                    Instant.now(),
                    Instant.now()));
        }
        assertThatThrownBy(() -> StorefrontSchemaPolicy.validateSections(tooMany))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void typedPaginationCursorsAreTenantFilterAndSortBoundAndTamperProof() {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) (i + 11);
        }
        CatalogCursorCodec codec = new CatalogCursorCodec(Base64.getEncoder().encodeToString(key), false);
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();

        String cursor = codec.encodeTyped(
                tenantA, "public-products", "q=linen|cat=home", "PRICE_ASC", 199900L, 1733011200L, itemId);
        DecodedTypedCursor decoded =
                codec.decodeTypedAndVerify(cursor, tenantA, "public-products", "q=linen|cat=home", "PRICE_ASC");
        assertThat(decoded.primaryKey()).isEqualTo(199900L);
        assertThat(decoded.secondaryKey()).isEqualTo(1733011200L);
        assertThat(decoded.id()).isEqualTo(itemId);

        assertThatThrownBy(() ->
                        codec.decodeTypedAndVerify(cursor, tenantB, "public-products", "q=linen|cat=home", "PRICE_ASC"))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.BAD_REQUEST));
        assertThatThrownBy(() -> codec.decodeTypedAndVerify(
                        cursor, tenantA, "public-products", "q=linen|cat=other", "PRICE_ASC"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> codec.decodeTypedAndVerify(
                        cursor, tenantA, "public-products", "q=linen|cat=home", "PRICE_DESC"))
                .isInstanceOf(CommerceOsException.class);

        // Tampered payload rejected
        String[] parts = cursor.split("\\.");
        String tampered =
                Base64.getUrlEncoder().withoutPadding().encodeToString("tampered".getBytes(StandardCharsets.UTF_8))
                        + "."
                        + parts[1];
        assertThatThrownBy(() -> codec.decodeTypedAndVerify(
                        tampered, tenantA, "public-products", "q=linen|cat=home", "PRICE_ASC"))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void categoryAndCidrPoliciesValidateSafely() {
        List<FieldViolation> violations = new ArrayList<>();
        assertThat(CategoryInputPolicy.normalizeCategorySlug("  Home_Linen-01  ", "/slug", violations))
                .isEqualTo("home_linen-01");
        assertThat(violations).isNotEmpty(); // underscore invalid in canonical slug

        IpCidrMatcher matcher = IpCidrMatcher.parse(List.of("10.0.0.0/8", "fd00::/8"));
        assertThat(matcher.matches("10.12.34.56")).isTrue();
        assertThat(matcher.matches("192.168.1.1")).isFalse();
        assertThat(matcher.matches("fd12::1")).isTrue();
        assertThat(matcher.matches("not-an-ip")).isFalse();
    }

    @Test
    void publicRateLimiterEnforcesTrustedProxyIpAndOutagePolicies() {
        StringRedisTemplate failingRedis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                throw new QueryTimeoutException("Simulated Redis outage");
            }
        };
        RedisPublicRateLimiter limiter = new RedisPublicRateLimiter(failingRedis, true, List.of("10.0.0.0/8"));

        MockHttpServletRequest untrustedReq = new MockHttpServletRequest();
        untrustedReq.setRemoteAddr("198.51.100.20");
        untrustedReq.addHeader("X-Forwarded-For", "203.0.113.99");
        assertThat(limiter.resolveClientIp(untrustedReq)).isEqualTo("198.51.100.20");

        MockHttpServletRequest trustedProxyReq = new MockHttpServletRequest();
        trustedProxyReq.setRemoteAddr("10.1.2.3");
        trustedProxyReq.addHeader("X-Forwarded-For", "203.0.113.50, 203.0.113.99");
        assertThat(limiter.resolveClientIp(trustedProxyReq)).isEqualTo("203.0.113.99");

        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();

        // FAIL_CLOSED throws 503 AUTH_INFRASTRUCTURE_UNAVAILABLE immediately
        assertThatThrownBy(() -> limiter.checkTenantIpLimit(
                        "suggest", tenantA, trustedProxyReq, 2, Duration.ofMinutes(1), OutagePolicy.FAIL_CLOSED))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE));

        // LOCAL_FALLBACK permits up to maxRequests then fails closed with 429 RATE_LIMIT_EXCEEDED
        limiter.checkTenantIpLimit(
                "suggest", tenantA, trustedProxyReq, 2, Duration.ofMinutes(1), OutagePolicy.LOCAL_FALLBACK);
        limiter.checkTenantIpLimit(
                "suggest", tenantA, trustedProxyReq, 2, Duration.ofMinutes(1), OutagePolicy.LOCAL_FALLBACK);
        assertThatThrownBy(() -> limiter.checkTenantIpLimit(
                        "suggest", tenantA, trustedProxyReq, 2, Duration.ofMinutes(1), OutagePolicy.LOCAL_FALLBACK))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.RATE_LIMIT_EXCEEDED));

        // Different tenant bucket from same IP remains unaffected
        limiter.checkTenantIpLimit(
                "suggest", tenantB, trustedProxyReq, 2, Duration.ofMinutes(1), OutagePolicy.LOCAL_FALLBACK);
    }

    @Test
    void publicRateLimiterPeelsMultiHopTrustedProxiesAndRejectsMalformedChains() {
        StringRedisTemplate noopRedis = new StringRedisTemplate();
        RedisPublicRateLimiter limiter =
                new RedisPublicRateLimiter(noopRedis, true, List.of("10.0.0.0/8", "172.16.0.0/12"));

        // Multi-hop trusted proxy chain right-to-left peeling ignores spoofed left hops
        MockHttpServletRequest multiHopReq = new MockHttpServletRequest();
        multiHopReq.setRemoteAddr("10.0.0.1");
        multiHopReq.addHeader("X-Forwarded-For", "198.51.100.1, 203.0.113.9, 172.16.4.2, 10.1.0.5");
        assertThat(limiter.resolveClientIp(multiHopReq)).isEqualTo("203.0.113.9");

        // Duplicate X-Forwarded-For header lines appended by edge proxies are peeled in order
        MockHttpServletRequest dupHeaderReq = new MockHttpServletRequest();
        dupHeaderReq.setRemoteAddr("10.0.0.2");
        dupHeaderReq.addHeader("X-Forwarded-For", "198.51.100.1");
        dupHeaderReq.addHeader("X-Forwarded-For", "203.0.113.77, 10.5.0.1");
        assertThat(limiter.resolveClientIp(dupHeaderReq)).isEqualTo("203.0.113.77");

        // Malformed or empty comma elements fall back safely to socket remoteAddr
        MockHttpServletRequest malformedReq = new MockHttpServletRequest();
        malformedReq.setRemoteAddr("10.0.0.3");
        malformedReq.addHeader("X-Forwarded-For", "203.0.113.9, not-an-ip, 10.1.0.5");
        assertThat(limiter.resolveClientIp(malformedReq)).isEqualTo("10.0.0.3");

        MockHttpServletRequest trailingCommaReq = new MockHttpServletRequest();
        trailingCommaReq.setRemoteAddr("10.0.0.4");
        trailingCommaReq.addHeader("X-Forwarded-For", "203.0.113.9, ");
        assertThat(limiter.resolveClientIp(trailingCommaReq)).isEqualTo("10.0.0.4");

        MockHttpServletRequest allProxiesReq = new MockHttpServletRequest();
        allProxiesReq.setRemoteAddr("10.0.0.5");
        allProxiesReq.addHeader("X-Forwarded-For", "10.1.0.2, 172.16.0.8");
        assertThat(limiter.resolveClientIp(allProxiesReq)).isEqualTo("10.0.0.5");
    }

    @Test
    void storefrontStartupValidatorRequiresFailClosedRateLimitInProdAndDefaultsSafely() {
        StorefrontProperties defaults = new StorefrontProperties(false, null);
        assertThat(defaults.search().rateLimit().redisOutagePolicy()).isEqualTo(OutagePolicy.FAIL_CLOSED);

        MockEnvironment prodEnv = new MockEnvironment().withProperty("dummy", "1");
        prodEnv.setActiveProfiles("prod");

        StorefrontProperties prodLocalFallback = new StorefrontProperties(
                false,
                new StorefrontProperties.SearchProperties(new StorefrontProperties.RateLimitProperties(
                        Duration.ofMinutes(1), 30, OutagePolicy.LOCAL_FALLBACK)));
        assertThatThrownBy(() -> new StorefrontStartupValidator(prodLocalFallback, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("FAIL_CLOSED");

        new StorefrontStartupValidator(defaults, prodEnv).afterPropertiesSet();
    }
}
