package com.commerceos.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.CustomDomainPolicy;
import com.commerceos.tenancy.application.HostnameNormalizer;
import com.commerceos.tenancy.application.MerchantDomainService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for Phase 10C.1 custom hostname canonicalization, Unicode spoofing defenses,
 * configuration-driven protected namespace checks, and domain-separated challenge digests.
 */
class CustomDomainPolicyUnitTests {

    @Test
    void normalizesValidCustomDomainsIncludingSingleTrailingDotAndSingleScriptIdn() {
        assertThat(HostnameNormalizer.normalizeCustomDomainInput("  SHOP.Example-Store.COM  "))
                .isEqualTo("shop.example-store.com");
        assertThat(HostnameNormalizer.normalizeCustomDomainInput("shop.example-store.com."))
                .isEqualTo("shop.example-store.com");
        assertThat(HostnameNormalizer.normalizeCustomDomainInput("caf\u00e9.example.com"))
                .isEqualTo("xn--caf-dma.example.com");
        // NFD decomposed "e" + combining acute normalizes identically to NFC.
        assertThat(HostnameNormalizer.normalizeCustomDomainInput("cafe\u0301.example.com"))
                .isEqualTo("xn--caf-dma.example.com");
        // HTTP header parser remains strict against trailing dots.
        assertThatThrownBy(() -> HostnameNormalizer.normalizeRequestHostHeader("shop.example-store.com."))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void rejectsMalformedUrlsPortsWildcardsIpsAndAmbiguousUnicode() {
        List<String> rejected = List.of(
                "",
                "   ",
                ".",
                "..",
                "shop.example.com..",
                ".shop.example.com",
                "shop..example.com",
                "https://shop.example.com",
                "http://shop.example.com/store",
                "shop.example.com/path",
                "shop.example.com\\path",
                "shop.example.com?foo=bar",
                "shop.example.com#frag",
                "user:pass@shop.example.com",
                "user@shop.example.com",
                "shop.example.com:8443",
                "*.example.com",
                "a.example.com,b.example.com",
                "shop example.com",
                "shop\texample.com",
                "shop\r\nexample.com",
                "127.0.0.1",
                "203.0.113.10",
                "[::1]",
                "shop.123",
                "singlelabel",
                "shop%2eexample.com",
                "shop\u200B.example.com", // zero-width space
                "shop\u202E.example.com", // bidi override
                "shop\uFEFF.example.com", // BOM
                "shop\uFF0Eexample.com", // fullwidth dot
                "shop\u3002example.com", // ideographic dot
                "shop\uFF61example.com", // halfwidth ideographic dot
                "s\u0430y.example.com", // Latin + Cyrillic homoglyph 'а'
                "a\u03b1.example.com", // Latin + Greek homoglyph 'α'
                "-lead.example.com",
                "trail-.example.com");
        for (String candidate : rejected) {
            assertThatThrownBy(() -> HostnameNormalizer.normalizeCustomDomainInput(candidate))
                    .as("Expected rejection for [%s]", candidate)
                    .isInstanceOf(CommerceOsException.class);
        }
    }

    @Test
    void enforcesManagedBaseDomainReservedSuffixesProtectedDomainsAndControlOrigins() {
        List<String> protectedDomains = List.of("commerceos.in", "*.brandshield.example");
        List<String> controlOrigins = List.of("https://app.control.example", "https://admin.ops.example:8443");

        assertThat(CustomDomainPolicy.validateCustomDomainCandidate(
                        "SHOP.Kitroom-Store.Example.", "commerceos.test", protectedDomains, controlOrigins))
                .isEqualTo("shop.kitroom-store.example");

        List<String> blocked = List.of(
                "commerceos.test",
                "kitroom.commerceos.test",
                "deep.sub.commerceos.test",
                "shop.localhost",
                "localhost",
                "foo.localdomain",
                "service.internal",
                "router.home.arpa",
                "ghost.invalid",
                "commerceos.in",
                "www.commerceos.in",
                "brandshield.example",
                "shop.brandshield.example",
                "app.control.example",
                "sub.app.control.example",
                "admin.ops.example");
        for (String candidate : blocked) {
            assertThatThrownBy(() -> CustomDomainPolicy.validateCustomDomainCandidate(
                            candidate, "commerceos.test", protectedDomains, controlOrigins))
                    .as("Expected policy rejection for [%s]", candidate)
                    .isInstanceOf(CommerceOsException.class);
        }
    }

    @Test
    void challengeDigestIsDomainSeparatedAcrossTenantDomainHostAndGeneration() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID domainA = UUID.randomUUID();
        String token = MerchantDomainService.generateChallengeToken();

        assertThat(token).startsWith("cos-verify-v1-");
        String base = MerchantDomainService.computeChallengeDigest(tenantA, domainA, "shop.a.example", 1, token);
        assertThat(base).matches("^[0-9a-f]{64}$");
        assertThat(MerchantDomainService.computeChallengeDigest(tenantB, domainA, "shop.a.example", 1, token))
                .isNotEqualTo(base);
        assertThat(MerchantDomainService.computeChallengeDigest(tenantA, UUID.randomUUID(), "shop.a.example", 1, token))
                .isNotEqualTo(base);
        assertThat(MerchantDomainService.computeChallengeDigest(tenantA, domainA, "shop.b.example", 1, token))
                .isNotEqualTo(base);
        assertThat(MerchantDomainService.computeChallengeDigest(tenantA, domainA, "shop.a.example", 2, token))
                .isNotEqualTo(base);
        assertThat(MerchantDomainService.computeChallengeDigest(tenantA, domainA, "shop.a.example", 1, token + "x"))
                .isNotEqualTo(base);
    }
}
