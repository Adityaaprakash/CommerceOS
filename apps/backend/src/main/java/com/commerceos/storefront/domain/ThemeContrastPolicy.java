package com.commerceos.storefront.domain;

import com.commerceos.shared.error.FieldViolation;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Deterministic WCAG 2.2 AA relative luminance and contrast evaluation aligned with
 * {@code ADR-016} and {@code packages/ui/src/theme/storefrontTheme.ts}.
 */
public final class ThemeContrastPolicy {

    public static final String CANVAS_BG_HEX = "#FAFAF8";
    public static final String SURFACE_BG_HEX = "#FFFFFF";
    public static final String SURFACE_SUBTLE_HEX = "#F4F4F5";
    public static final String PROTECTED_INK_HEX = "#171717";
    public static final String PROTECTED_MUTED_HEX = "#52525B";
    public static final String PROTECTED_BORDER_STRONG_HEX = "#85858E";
    public static final String PROTECTED_FOCUS_HEX = "#2563EB";
    public static final String PROTECTED_DANGER_HEX = "#B91C1C";
    public static final String PROTECTED_SUCCESS_HEX = "#166534";

    public static final double NORMAL_TEXT_MIN_RATIO = 4.5;
    public static final double NON_TEXT_UI_MIN_RATIO = 3.0;

    private ThemeContrastPolicy() {}

    public record ContrastCheckResult(
            String id,
            String label,
            String foregroundHex,
            String backgroundHex,
            double measuredRatio,
            double requiredRatio,
            boolean required,
            boolean passed,
            String guidance) {}

    public record ContrastEvaluation(
            boolean valid,
            String resolvedAccentInkHex,
            List<ContrastCheckResult> checks,
            List<FieldViolation> violations) {}

    public static double computeContrastRatio(String foregroundHex, String backgroundHex) {
        double l1 = relativeLuminance(foregroundHex);
        double l2 = relativeLuminance(backgroundHex);
        double lighter = Math.max(l1, l2);
        double darker = Math.min(l1, l2);
        return (lighter + 0.05) / (darker + 0.05);
    }

    public static double roundRatio(double ratio) {
        return BigDecimal.valueOf(ratio).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    public static ContrastEvaluation evaluateTheme(ThemeSettings settings) {
        String accent = settings.accentColor().trim().toUpperCase(Locale.ROOT);
        String onAccent = settings.onAccentColor().trim().toUpperCase(Locale.ROOT);

        double buttonRatio = computeContrastRatio(onAccent, accent);
        double accentOnCanvasRatio = computeContrastRatio(accent, CANVAS_BG_HEX);
        double accentOnSurfaceRatio = computeContrastRatio(accent, SURFACE_BG_HEX);
        boolean accentInkSafe =
                accentOnCanvasRatio >= NORMAL_TEXT_MIN_RATIO && accentOnSurfaceRatio >= NORMAL_TEXT_MIN_RATIO;
        String resolvedAccentInk = accentInkSafe ? accent : PROTECTED_INK_HEX;

        List<ContrastCheckResult> checks = new ArrayList<>();
        List<FieldViolation> violations = new ArrayList<>();

        addCheck(
                checks,
                violations,
                "accent-button-text",
                "Button label on accent fill",
                onAccent,
                accent,
                buttonRatio,
                NORMAL_TEXT_MIN_RATIO,
                true,
                "/settings/onAccentColor",
                "INVALID_CONTRAST_BUTTON_TEXT",
                "Use a darker accent or higher-contrast button label (e.g. #FFFFFF on dark fills or #171717 on mid-tones).");

        addCheck(
                checks,
                violations,
                "accent-on-canvas",
                "Accent boundary on page canvas",
                accent,
                CANVAS_BG_HEX,
                accentOnCanvasRatio,
                NON_TEXT_UI_MIN_RATIO,
                true,
                "/settings/accentColor",
                "INVALID_CONTRAST_ACCENT_CANVAS",
                "Light accent colors fail WCAG 1.4.11 UI contrast (>= 3.0:1) against #FAFAF8 canvas. Choose a darker accent.");

        addCheck(
                checks,
                violations,
                "accent-on-surface",
                "Accent boundary on card surface",
                accent,
                SURFACE_BG_HEX,
                accentOnSurfaceRatio,
                NON_TEXT_UI_MIN_RATIO,
                true,
                "/settings/accentColor",
                "INVALID_CONTRAST_ACCENT_SURFACE",
                "Light accent colors fail WCAG 1.4.11 UI contrast (>= 3.0:1) against #FFFFFF surface. Choose a darker accent.");

        // Informational ADR-016 accent-ink check (falls back automatically to protected #171717 when < 4.5:1)
        checks.add(new ContrastCheckResult(
                "accent-ink-text",
                "Accent used as inline text (protected fallback #171717)",
                accent,
                SURFACE_BG_HEX,
                roundRatio(accentOnSurfaceRatio),
                NORMAL_TEXT_MIN_RATIO,
                false,
                accentInkSafe,
                accentInkSafe
                        ? "Accent meets 4.5:1 text contrast on both canvas and white surface."
                        : "Protected fallback #171717 is applied automatically to inline accent text per ADR-016."));

        // Protected baseline design-system pairs (read-only assurance per ADR-016)
        addProtectedBaseline(checks, "body-ink-canvas", "Body text on canvas", PROTECTED_INK_HEX, CANVAS_BG_HEX, 4.5);
        addProtectedBaseline(
                checks,
                "muted-text-subtle",
                "Muted text on subtle surface",
                PROTECTED_MUTED_HEX,
                SURFACE_SUBTLE_HEX,
                4.5);
        addProtectedBaseline(
                checks,
                "border-strong-canvas",
                "Interactive border on canvas",
                PROTECTED_BORDER_STRONG_HEX,
                CANVAS_BG_HEX,
                3.0);
        addProtectedBaseline(
                checks, "focus-ring-surface", "Focus indicator on surface", PROTECTED_FOCUS_HEX, SURFACE_BG_HEX, 3.0);
        addProtectedBaseline(
                checks, "danger-text-surface", "Error feedback on surface", PROTECTED_DANGER_HEX, SURFACE_BG_HEX, 4.5);
        addProtectedBaseline(
                checks,
                "success-text-surface",
                "Success feedback on surface",
                PROTECTED_SUCCESS_HEX,
                SURFACE_BG_HEX,
                4.5);

        return new ContrastEvaluation(
                violations.isEmpty(), resolvedAccentInk, List.copyOf(checks), List.copyOf(violations));
    }

    private static void addCheck(
            List<ContrastCheckResult> checks,
            List<FieldViolation> violations,
            String id,
            String label,
            String fg,
            String bg,
            double rawRatio,
            double requiredRatio,
            boolean required,
            String fieldPointer,
            String code,
            String failGuidance) {
        double rounded = roundRatio(rawRatio);
        boolean passed = rawRatio >= requiredRatio;
        String guidance = passed ? "Meets WCAG 2.2 AA threshold." : failGuidance;
        checks.add(new ContrastCheckResult(id, label, fg, bg, rounded, requiredRatio, required, passed, guidance));
        if (required && !passed) {
            violations.add(new FieldViolation(
                    fieldPointer,
                    String.format(
                            Locale.ROOT,
                            "%s (%s on %s) measured %.2f:1, below required %.1f:1. %s",
                            label,
                            fg,
                            bg,
                            rounded,
                            requiredRatio,
                            failGuidance),
                    code));
        }
    }

    private static void addProtectedBaseline(
            List<ContrastCheckResult> checks, String id, String label, String fg, String bg, double minRatio) {
        double rawRatio = computeContrastRatio(fg, bg);
        checks.add(new ContrastCheckResult(
                id,
                label,
                fg,
                bg,
                roundRatio(rawRatio),
                minRatio,
                true,
                rawRatio >= minRatio,
                "Protected design-system token (ADR-016)."));
    }

    private static double relativeLuminance(String hex) {
        String clean = hex.trim().substring(1);
        double r = linearize(Integer.parseInt(clean.substring(0, 2), 16));
        double g = linearize(Integer.parseInt(clean.substring(2, 4), 16));
        double b = linearize(Integer.parseInt(clean.substring(4, 6), 16));
        return (0.2126 * r) + (0.7152 * g) + (0.0722 * b);
    }

    private static double linearize(int channel) {
        double srgb = channel / 255.0;
        return srgb <= 0.03928 ? srgb / 12.92 : Math.pow((srgb + 0.055) / 1.055, 2.4);
    }
}
