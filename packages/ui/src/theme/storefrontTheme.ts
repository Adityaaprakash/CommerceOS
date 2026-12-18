import type * as React from "react";

export type StorefrontFontPreset = "GEIST" | "INTER" | "SYSTEM";
export type StorefrontLayoutPreset = "EDITORIAL" | "COMPACT_GRID" | "SHOWCASE";

export interface StorefrontThemeInput {
  readonly brandName?: string;
  readonly accentColor?: string;
  readonly onAccentColor?: string;
  readonly fontPreset?: string;
  readonly layoutPreset?: string;
}

export interface ResolvedStorefrontTheme {
  readonly accentColor: string;
  readonly onAccentColor: string;
  readonly accentInkColor: string;
  readonly fontPreset: StorefrontFontPreset;
  readonly layoutPreset: StorefrontLayoutPreset;
  readonly fontFamily: string;
  readonly cssVariables: React.CSSProperties;
}

export const DEFAULT_ACCENT_COLOR = "#171717";
export const DEFAULT_ON_ACCENT_COLOR = "#FFFFFF";
export const PROTECTED_ACCENT_INK_COLOR = "#171717";
const CANVAS_BG_COLOR = "#FAFAF8";
const SURFACE_BG_COLOR = "#FFFFFF";
const HEX_COLOR_RE = /^#[0-9A-Fa-f]{6}$/;

const FONT_STACKS: Record<StorefrontFontPreset, string> = {
  GEIST: '"Geist", "Inter", system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
  INTER: '"Inter", system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
  SYSTEM: 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif',
};

function parseHexRgb(hex: string): readonly [number, number, number] {
  const clean = hex.slice(1);
  return [
    Number.parseInt(clean.slice(0, 2), 16),
    Number.parseInt(clean.slice(2, 4), 16),
    Number.parseInt(clean.slice(4, 6), 16),
  ];
}

function relativeLuminance(hex: string): number {
  const [r, g, b] = parseHexRgb(hex).map((channel) => {
    const srgb = channel / 255;
    return srgb <= 0.03928 ? srgb / 12.92 : ((srgb + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r! + 0.7152 * g! + 0.0722 * b!;
}

/** Computes WCAG 2.x contrast ratio between two `#RRGGBB` colors. */
export function computeContrastRatio(foregroundHex: string, backgroundHex: string): number {
  const l1 = relativeLuminance(foregroundHex);
  const l2 = relativeLuminance(backgroundHex);
  const lighter = Math.max(l1, l2);
  const darker = Math.min(l1, l2);
  return (lighter + 0.05) / (darker + 0.05);
}

function isSafeHex(value: unknown): value is string {
  return typeof value === "string" && HEX_COLOR_RE.test(value.trim());
}

function normalizeFontPreset(raw: unknown): StorefrontFontPreset {
  if (raw === "GEIST" || raw === "INTER" || raw === "SYSTEM") {
    return raw;
  }
  return "GEIST";
}

function normalizeLayoutPreset(raw: unknown): StorefrontLayoutPreset {
  if (raw === "EDITORIAL" || raw === "COMPACT_GRID" || raw === "SHOWCASE") {
    return raw;
  }
  return "EDITORIAL";
}

/**
 * Resolves a constrained, WCAG 2.2 AA contrast-safe CSS variable map for a single tenant
 * without mutating global styles or accepting arbitrary CSS expressions.
 */
export function resolveSafeStorefrontTheme(
  input?: StorefrontThemeInput | null,
): ResolvedStorefrontTheme {
  let accentColor = DEFAULT_ACCENT_COLOR;
  let onAccentColor = DEFAULT_ON_ACCENT_COLOR;

  if (input && isSafeHex(input.accentColor) && isSafeHex(input.onAccentColor)) {
    const candidateAccent = input.accentColor.trim().toUpperCase();
    const candidateOnAccent = input.onAccentColor.trim().toUpperCase();
    const buttonContrast = computeContrastRatio(candidateOnAccent, candidateAccent);
    if (buttonContrast >= 4.5) {
      accentColor = candidateAccent;
      onAccentColor = candidateOnAccent;
    }
  }

  // Protected accent-ink stays high contrast (>= 4.5:1) against both canvas and white surface (ADR-016).
  const accentInkSafe =
    computeContrastRatio(accentColor, CANVAS_BG_COLOR) >= 4.5 &&
    computeContrastRatio(accentColor, SURFACE_BG_COLOR) >= 4.5;
  const accentInkColor = accentInkSafe ? accentColor : PROTECTED_ACCENT_INK_COLOR;

  const fontPreset = normalizeFontPreset(input?.fontPreset);
  const layoutPreset = normalizeLayoutPreset(input?.layoutPreset);
  const fontFamily = FONT_STACKS[fontPreset];

  const cssVariables = {
    "--cos-accent": accentColor,
    "--cos-on-accent": onAccentColor,
    "--cos-accent-ink": accentInkColor,
    "--cos-font-sans": fontFamily,
  } as React.CSSProperties;

  return {
    accentColor,
    onAccentColor,
    accentInkColor,
    fontPreset,
    layoutPreset,
    fontFamily,
    cssVariables,
  };
}
