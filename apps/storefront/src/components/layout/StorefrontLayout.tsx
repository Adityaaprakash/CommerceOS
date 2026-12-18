import * as React from "react";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { resolveSafeStorefrontTheme, type ResolvedStorefrontTheme } from "@commerceos/ui";
import type { SsrShopperSession } from "../../lib/auth/session-types";
import {
  buildStorefrontFooterData,
  buildStorefrontNavigation,
  resolveStorefrontBrandName,
} from "../../lib/navigation/storefront-navigation";
import { ShopperSessionProvider } from "../auth/ShopperSessionProvider";
import { StorefrontFooter } from "./StorefrontFooter";
import { StorefrontHeader } from "./StorefrontHeader";

export interface StorefrontLayoutProps {
  readonly config: StorefrontConfigResponse;
  readonly session?: SsrShopperSession;
  readonly cspNonce?: string;
  readonly children: React.ReactNode;
}

const SAFE_HEX_COLOR_RE = /^#[0-9A-F]{6}$/;

function sanitizeCssFontFamily(value: string): string {
  if (/[{};<>\\]|url\s*\(/i.test(value)) {
    return 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif';
  }
  return value;
}

function buildSafeThemeCssSheet(theme: ResolvedStorefrontTheme): string {
  const accent = SAFE_HEX_COLOR_RE.test(theme.accentColor) ? theme.accentColor : "#171717";
  const onAccent = SAFE_HEX_COLOR_RE.test(theme.onAccentColor) ? theme.onAccentColor : "#FFFFFF";
  const accentInk = SAFE_HEX_COLOR_RE.test(theme.accentInkColor) ? theme.accentInkColor : "#171717";
  const fontSans = sanitizeCssFontFamily(theme.fontFamily);

  return `[data-cos-theme-scope="storefront"]{--cos-accent:${accent};--cos-on-accent:${onAccent};--cos-accent-ink:${accentInk};--cos-font-sans:${fontSans};}`;
}

export function StorefrontLayout({
  config,
  session = { status: "ANONYMOUS" },
  cspNonce,
  children,
}: StorefrontLayoutProps) {
  const brandName = resolveStorefrontBrandName(config);
  const navigationItems = buildStorefrontNavigation(config);
  const footerData = buildStorefrontFooterData(config);
  const resolvedTheme = resolveSafeStorefrontTheme(config.theme?.settings);
  const useNoncedStyleTag = Boolean(cspNonce && cspNonce.trim().length > 0);

  return (
    <ShopperSessionProvider initialSession={session}>
      {useNoncedStyleTag ? (
        <style nonce={cspNonce}>{buildSafeThemeCssSheet(resolvedTheme)}</style>
      ) : null}
      <div
        data-cos-theme-scope="storefront"
        style={useNoncedStyleTag ? undefined : resolvedTheme.cssVariables}
        data-layout-preset={resolvedTheme.layoutPreset}
        className="flex min-h-screen flex-col bg-canvas text-ink"
      >
        <a
          href="#main-content"
          className="sr-only focus:not-sr-only focus:fixed focus:left-4 focus:top-4 focus:z-50 focus:rounded-[6px] focus:bg-surface focus:px-4 focus:py-2 focus:text-sm focus:font-medium focus:text-ink"
        >
          Skip to main content
        </a>

        <StorefrontHeader
          brandName={brandName}
          navigationItems={navigationItems}
          publishedPages={footerData.publishedPages}
        />

        <main id="main-content" className="flex-1">
          {children}
        </main>

        <StorefrontFooter data={footerData} />
      </div>
    </ShopperSessionProvider>
  );
}
