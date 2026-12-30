import { computeContrastRatio } from "@commerceos/ui";

export const CANVAS_BG_HEX = "#FAFAF8";
export const SURFACE_BG_HEX = "#FFFFFF";
export const SURFACE_SUBTLE_HEX = "#F4F4F5";
export const PROTECTED_INK_HEX = "#171717";
export const PROTECTED_MUTED_HEX = "#52525B";
export const PROTECTED_BORDER_STRONG_HEX = "#85858E";
export const PROTECTED_FOCUS_HEX = "#2563EB";
export const PROTECTED_DANGER_HEX = "#B91C1C";
export const PROTECTED_SUCCESS_HEX = "#166534";

export const HEX_COLOR_RE = /^#[0-9A-Fa-f]{6}$/;
const CSS_INJECTION_RE = /(url\s*\(|expression\s*\(|@import|var\s*\(|--[a-z0-9_-]+\s*:)/i;
const CSS_DELIMITER_RE = /[;{}<>\\]/;
const UNSAFE_URI_RE = /(javascript|data|vbscript|file)\s*:/i;
const HTML_TAG_RE = /<\s*\/?[a-zA-Z!][^>]*>/;
const INLINE_EVENT_RE = /\bon[a-z]+\s*=/i;

export interface ThemeNavDraft {
  readonly label: string;
  readonly href: string;
}

export interface ThemeFormState {
  readonly presetCode: string;
  readonly brandName: string;
  readonly accentColor: string;
  readonly onAccentColor: string;
  readonly fontPreset: string;
  readonly layoutPreset: string;
  readonly tagline: string;
  readonly showPolicyLinks: boolean;
  readonly logoMediaId: string;
  readonly navigation: readonly ThemeNavDraft[];
}

export interface LocalContrastCheck {
  readonly id: string;
  readonly label: string;
  readonly foregroundHex: string;
  readonly backgroundHex: string;
  readonly measuredRatio: number | null;
  readonly requiredRatio: number;
  readonly required: boolean;
  readonly passed: boolean;
  readonly guidance: string;
}

export interface LocalContrastEvaluation {
  readonly valid: boolean;
  readonly resolvedAccentInkHex: string;
  readonly checks: readonly LocalContrastCheck[];
}

function roundRatio(ratio: number): number {
  return Math.round(ratio * 100) / 100;
}

export function normalizeHexInput(raw: string): string {
  return raw.trim().toUpperCase();
}

export function evaluateLocalThemeContrast(
  accentColorRaw: string,
  onAccentColorRaw: string,
): LocalContrastEvaluation {
  const accentValid = HEX_COLOR_RE.test(accentColorRaw.trim());
  const onAccentValid = HEX_COLOR_RE.test(onAccentColorRaw.trim());
  const accent = accentValid ? normalizeHexInput(accentColorRaw) : "";
  const onAccent = onAccentValid ? normalizeHexInput(onAccentColorRaw) : "";

  if (!accentValid || !onAccentValid) {
    return {
      valid: false,
      resolvedAccentInkHex: PROTECTED_INK_HEX,
      checks: [
        {
          id: "accent-button-text",
          label: "Button label on accent fill",
          foregroundHex: onAccent || onAccentColorRaw,
          backgroundHex: accent || accentColorRaw,
          measuredRatio: null,
          requiredRatio: 4.5,
          required: true,
          passed: false,
          guidance: "Enter valid 6-digit hex colors (for example #0F4C5C and #FFFFFF).",
        },
      ],
    };
  }

  const buttonRatio = computeContrastRatio(onAccent, accent);
  const canvasRatio = computeContrastRatio(accent, CANVAS_BG_HEX);
  const surfaceRatio = computeContrastRatio(accent, SURFACE_BG_HEX);
  const accentInkSafe = canvasRatio >= 4.5 && surfaceRatio >= 4.5;

  const checks: LocalContrastCheck[] = [
    {
      id: "accent-button-text",
      label: "Button label on accent fill",
      foregroundHex: onAccent,
      backgroundHex: accent,
      measuredRatio: roundRatio(buttonRatio),
      requiredRatio: 4.5,
      required: true,
      passed: buttonRatio >= 4.5,
      guidance:
        buttonRatio >= 4.5
          ? "Meets WCAG 2.2 AA normal text contrast."
          : "Use a darker accent or higher-contrast label color (e.g. #FFFFFF on dark fills).",
    },
    {
      id: "accent-on-canvas",
      label: "Accent boundary on page canvas",
      foregroundHex: accent,
      backgroundHex: CANVAS_BG_HEX,
      measuredRatio: roundRatio(canvasRatio),
      requiredRatio: 3.0,
      required: true,
      passed: canvasRatio >= 3.0,
      guidance:
        canvasRatio >= 3.0
          ? "Meets WCAG 1.4.11 non-text UI contrast on canvas."
          : "Light accents fail >= 3.0:1 against #FAFAF8 canvas. Choose a darker accent.",
    },
    {
      id: "accent-on-surface",
      label: "Accent boundary on card surface",
      foregroundHex: accent,
      backgroundHex: SURFACE_BG_HEX,
      measuredRatio: roundRatio(surfaceRatio),
      requiredRatio: 3.0,
      required: true,
      passed: surfaceRatio >= 3.0,
      guidance:
        surfaceRatio >= 3.0
          ? "Meets WCAG 1.4.11 non-text UI contrast on white surfaces."
          : "Light accents fail >= 3.0:1 against #FFFFFF surface. Choose a darker accent.",
    },
    {
      id: "accent-ink-text",
      label: "Accent used as inline text (protected fallback #171717)",
      foregroundHex: accent,
      backgroundHex: SURFACE_BG_HEX,
      measuredRatio: roundRatio(surfaceRatio),
      requiredRatio: 4.5,
      required: false,
      passed: accentInkSafe,
      guidance: accentInkSafe
        ? "Accent passes >= 4.5:1 inline text contrast on canvas and white surfaces."
        : "Protected fallback #171717 applies automatically to inline accent text per ADR-016.",
    },
    {
      id: "body-ink-canvas",
      label: "Body text on canvas (protected)",
      foregroundHex: PROTECTED_INK_HEX,
      backgroundHex: CANVAS_BG_HEX,
      measuredRatio: roundRatio(computeContrastRatio(PROTECTED_INK_HEX, CANVAS_BG_HEX)),
      requiredRatio: 4.5,
      required: true,
      passed: true,
      guidance: "Protected design-system token (ADR-016).",
    },
    {
      id: "border-strong-canvas",
      label: "Interactive border on canvas (protected)",
      foregroundHex: PROTECTED_BORDER_STRONG_HEX,
      backgroundHex: CANVAS_BG_HEX,
      measuredRatio: roundRatio(computeContrastRatio(PROTECTED_BORDER_STRONG_HEX, CANVAS_BG_HEX)),
      requiredRatio: 3.0,
      required: true,
      passed: true,
      guidance: "Protected design-system token (ADR-016).",
    },
  ];

  const requiredFailed = checks.some((c) => c.required && !c.passed);
  return {
    valid: !requiredFailed,
    resolvedAccentInkHex: accentInkSafe ? accent : PROTECTED_INK_HEX,
    checks,
  };
}

export function hasDisallowedMarkupOrUnsafeUri(value: string): boolean {
  return (
    CSS_INJECTION_RE.test(value) ||
    UNSAFE_URI_RE.test(value) ||
    HTML_TAG_RE.test(value) ||
    INLINE_EVENT_RE.test(value)
  );
}

export function hasDisallowedMarkupOrCss(value: string): boolean {
  return CSS_DELIMITER_RE.test(value) || hasDisallowedMarkupOrUnsafeUri(value);
}

export function validateThemeFormClient(state: ThemeFormState): readonly string[] {
  const errors: string[] = [];
  const brand = state.brandName.trim();
  if (brand.length < 1 || brand.length > 120) {
    errors.push("Brand name must be between 1 and 120 characters.");
  } else if (hasDisallowedMarkupOrCss(brand)) {
    errors.push("Brand name contains disallowed CSS or HTML characters.");
  }

  const tagline = state.tagline.trim();
  if (tagline.length > 160) {
    errors.push("Footer tagline must be at most 160 characters.");
  } else if (tagline.length > 0 && hasDisallowedMarkupOrCss(tagline)) {
    errors.push("Footer tagline contains disallowed CSS or HTML characters.");
  }

  if (!HEX_COLOR_RE.test(state.accentColor.trim())) {
    errors.push("Accent color must be a valid 6-digit hex color (e.g. #171717).");
  }
  if (!HEX_COLOR_RE.test(state.onAccentColor.trim())) {
    errors.push("Button label color must be a valid 6-digit hex color (e.g. #FFFFFF).");
  }

  if (state.navigation.length > 8) {
    errors.push("At most 8 navigation items are allowed.");
  }
  state.navigation.forEach((item, idx) => {
    const label = item.label.trim();
    const href = item.href.trim();
    if (label.length < 1 || label.length > 40 || hasDisallowedMarkupOrCss(label)) {
      errors.push(`Navigation item ${idx + 1} label must be 1–40 safe plain-text characters.`);
    }
    if (
      !href.startsWith("/") ||
      href.startsWith("//") ||
      href.length > 240 ||
      hasDisallowedMarkupOrCss(href)
    ) {
      errors.push(
        `Navigation item ${idx + 1} path must be a relative storefront route starting with '/'.`,
      );
    }
  });

  return errors;
}

export function serializeThemeForm(state: ThemeFormState): string {
  return JSON.stringify({
    presetCode: state.presetCode,
    brandName: state.brandName.trim(),
    accentColor: normalizeHexInput(state.accentColor),
    onAccentColor: normalizeHexInput(state.onAccentColor),
    fontPreset: state.fontPreset,
    layoutPreset: state.layoutPreset,
    tagline: state.tagline.trim(),
    showPolicyLinks: state.showPolicyLinks,
    logoMediaId: state.logoMediaId.trim(),
    navigation: state.navigation.map((n) => ({ label: n.label.trim(), href: n.href.trim() })),
  });
}
