package com.commerceos.storefront;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.domain.ThemeContrastPolicy;
import com.commerceos.storefront.domain.ThemeContrastPolicy.ContrastEvaluation;
import com.commerceos.storefront.domain.ThemeFooterConfig;
import com.commerceos.storefront.domain.ThemeNavItem;
import com.commerceos.storefront.domain.ThemeSettings;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure unit verification for Phase 10B.1 constrained theme schema, CSS/script/URL rejection,
 * reserved page slugs, and deterministic WCAG 2.2 AA contrast enforcement (ADR-016).
 */
class ThemeContrastAndSchemaUnitTests {

    @Test
    void acceptsValidAccessibleThemeConfigurationsAndPreservesBackwardCompat() {
        ThemeSettings legacyCompatible = new ThemeSettings(
                "Kitroom Apparel",
                "#171717",
                "#FFFFFF",
                "GEIST",
                "EDITORIAL",
                List.of(new ThemeNavItem("Collections", "/collections")),
                new ThemeFooterConfig("Quiet editorial storefront.", true));
        ThemeSettings validated = StorefrontSchemaPolicy.validateThemeSettings(legacyCompatible);
        assertThat(validated.logoMediaId()).isNull();
        assertThat(validated.accentColor()).isEqualTo("#171717");

        ContrastEvaluation evalDark = ThemeContrastPolicy.evaluateTheme(validated);
        assertThat(evalDark.valid()).isTrue();
        assertThat(evalDark.resolvedAccentInkHex()).isEqualTo("#171717");
        assertThat(evalDark.violations()).isEmpty();

        UUID logoId = UUID.randomUUID();
        ThemeSettings withLogo = new ThemeSettings(
                "Loomcraft Goods",
                "#0f4c5c",
                "#ffffff",
                "inter",
                "showcase",
                List.of(new ThemeNavItem("Shop", "/products")),
                new ThemeFooterConfig("Woven canvas goods.", true),
                logoId);
        ThemeSettings validatedWithLogo = StorefrontSchemaPolicy.validateThemeSettings(withLogo);
        assertThat(validatedWithLogo.logoMediaId()).isEqualTo(logoId);
        assertThat(validatedWithLogo.accentColor()).isEqualTo("#0F4C5C");
        assertThat(validatedWithLogo.fontPreset()).isEqualTo("INTER");
        assertThat(ThemeContrastPolicy.evaluateTheme(validatedWithLogo).valid()).isTrue();
    }

    @Test
    void rejectsUnsafeLightAccentsAndLowContrastButtonPairsWithActionableViolations() {
        // Light yellow, pale gray, white, and soft sky accents fail WCAG 1.4.11 (>= 3.0:1) on #FAFAF8 / #FFFFFF
        for (String unsafeLightAccent : List.of("#FACC15", "#E5E7EB", "#FFFFFF", "#FDE68A", "#93C5FD")) {
            ThemeSettings light = new ThemeSettings(
                    "Brand",
                    unsafeLightAccent,
                    "#171717",
                    "GEIST",
                    "EDITORIAL",
                    List.of(),
                    new ThemeFooterConfig("Footer", true));
            ContrastEvaluation eval = ThemeContrastPolicy.evaluateTheme(light);
            assertThat(eval.valid())
                    .as("Expected light accent %s to fail contrast validation", unsafeLightAccent)
                    .isFalse();
            assertThat(eval.violations())
                    .anyMatch(v -> "/settings/accentColor".equals(v.pointer())
                            && v.message().contains("3.0:1"));
        }

        // Dark label on dark fill fails WCAG 1.4.3 (>= 4.5:1)
        ThemeSettings badButtonText = new ThemeSettings(
                "Brand", "#1E293B", "#334155", "GEIST", "EDITORIAL", List.of(), new ThemeFooterConfig("Footer", true));
        ContrastEvaluation evalBtn = ThemeContrastPolicy.evaluateTheme(badButtonText);
        assertThat(evalBtn.valid()).isFalse();
        assertThat(evalBtn.violations())
                .anyMatch(v -> "/settings/onAccentColor".equals(v.pointer())
                        && "INVALID_CONTRAST_BUTTON_TEXT".equals(v.code())
                        && v.message().contains("4.5:1"));

        // Mid-tone accent (#7C8594 ~ 3.55:1 on white) passes 3.0:1 UI check with dark text,
        // while ADR-016 fallback keeps accentInk protected at #171717 (< 4.5:1).
        ThemeSettings midTone = new ThemeSettings(
                "Brand",
                "#6E7685",
                "#FFFFFF",
                "SYSTEM",
                "COMPACT_GRID",
                List.of(),
                new ThemeFooterConfig("Footer", true));
        ContrastEvaluation evalMid = ThemeContrastPolicy.evaluateTheme(midTone);
        assertThat(evalMid.violations()).isEmpty();
        assertThat(evalMid.resolvedAccentInkHex()).isEqualTo(ThemeContrastPolicy.PROTECTED_INK_HEX);
    }

    @Test
    void rejectsArbitraryCssScriptInjectionUnsafeUrlsAndReservedPageSlugs() {
        List<String> forbiddenTexts = List.of(
                "Brand; color: red",
                "Brand { display: none }",
                "url(https://evil.example/a.png)",
                "@import url(foo.css)",
                "expression(alert(1))",
                "var(--cos-evil)",
                "<script>alert(1)</script>",
                "Hello <img onerror=alert(1)>",
                "javascript:alert(1)",
                "data:text/html,<script>",
                "bad\u202Ebidi");
        for (String bad : forbiddenTexts) {
            ThemeSettings candidate = new ThemeSettings(
                    bad, "#171717", "#FFFFFF", "GEIST", "EDITORIAL", List.of(), new ThemeFooterConfig("Tagline", true));
            assertThatThrownBy(() -> StorefrontSchemaPolicy.validateThemeSettings(candidate))
                    .as("Expected forbidden input rejected: %s", bad)
                    .isInstanceOf(CommerceOsException.class)
                    .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                            .isEqualTo(ApiErrorCode.VALIDATION_FAILED));
        }

        for (String badHref : List.of(
                "javascript:alert(1)",
                "data:text/html,x",
                "vbscript:msgbox(1)",
                "file:///etc/passwd",
                "//evil.example/x",
                "https://evil.example/x",
                "/ok;color:red")) {
            ThemeSettings badNav = new ThemeSettings(
                    "Brand",
                    "#171717",
                    "#FFFFFF",
                    "GEIST",
                    "EDITORIAL",
                    List.of(new ThemeNavItem("Link", badHref)),
                    new ThemeFooterConfig("Tagline", true));
            assertThatThrownBy(() -> StorefrontSchemaPolicy.validateThemeSettings(badNav))
                    .as("Expected unsafe href rejected: %s", badHref)
                    .isInstanceOf(CommerceOsException.class);
        }

        for (String reserved :
                List.of("home", "products", "collections", "cart", "checkout", "account", "auth", "api")) {
            assertThatThrownBy(() -> StorefrontSchemaPolicy.requireNonReservedPageSlug(reserved))
                    .isInstanceOf(CommerceOsException.class);
        }
        assertThat(StorefrontSchemaPolicy.requireNonReservedPageSlug("  About-Us  "))
                .isEqualTo("about-us");
    }
}
