import type { ResolvedStorefrontTheme } from "@commerceos/ui";

const SAFE_HEX_COLOR_RE = /^#[0-9A-F]{6}$/;

function sanitizeCssFontFamily(value: string): string {
  if (/[{};<>\\]|url\s*\(/i.test(value)) {
    return 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif';
  }
  return value;
}

export function buildSafeThemeCssSheet(theme: ResolvedStorefrontTheme): string {
  const accent = SAFE_HEX_COLOR_RE.test(theme.accentColor) ? theme.accentColor : "#171717";
  const onAccent = SAFE_HEX_COLOR_RE.test(theme.onAccentColor) ? theme.onAccentColor : "#FFFFFF";
  const accentInk = SAFE_HEX_COLOR_RE.test(theme.accentInkColor) ? theme.accentInkColor : "#171717";
  const fontSans = sanitizeCssFontFamily(theme.fontFamily);

  return `[data-cos-theme-scope="storefront"]{--cos-accent:${accent};--cos-on-accent:${onAccent};--cos-accent-ink:${accentInk};--cos-font-sans:${fontSans};}`;
}
