import * as React from "react";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { resolveSafeStorefrontTheme } from "@commerceos/ui";
import type { SsrShopperSession } from "../../lib/auth/session-types";
import type { CartBootstrapState } from "../../lib/cart/cart-contract";
import {
  buildStorefrontFooterData,
  buildStorefrontNavigation,
  resolveStorefrontBrandName,
} from "../../lib/navigation/storefront-navigation";
import { buildSafeThemeCssSheet } from "../../lib/security/theme-stylesheet";
import { ShopperSessionProvider } from "../auth/ShopperSessionProvider";
import { CartDrawer } from "../cart/CartDrawer";
import { CartProvider } from "../cart/CartProvider";
import { StorefrontFooter } from "./StorefrontFooter";
import { StorefrontHeader } from "./StorefrontHeader";

export interface StorefrontLayoutProps {
  readonly config: StorefrontConfigResponse;
  readonly session?: SsrShopperSession;
  readonly initialCart?: CartBootstrapState;
  readonly cspNonce?: string;
  readonly themeStylesheetHref?: string;
  readonly children: React.ReactNode;
}

export function StorefrontLayout({
  config,
  session = { status: "ANONYMOUS" },
  initialCart,
  cspNonce,
  themeStylesheetHref,
  children,
}: StorefrontLayoutProps) {
  const brandName = resolveStorefrontBrandName(config);
  const navigationItems = buildStorefrontNavigation(config);
  const footerData = buildStorefrontFooterData(config);
  const resolvedTheme = resolveSafeStorefrontTheme(config.theme?.settings);
  const useNoncedStyleTag = Boolean(cspNonce && cspNonce.trim().length > 0);
  const useExternalStylesheet = !useNoncedStyleTag && Boolean(themeStylesheetHref);

  return (
    <ShopperSessionProvider initialSession={session}>
      <CartProvider initialCart={initialCart}>
        {useNoncedStyleTag ? (
          <style nonce={cspNonce}>{buildSafeThemeCssSheet(resolvedTheme)}</style>
        ) : null}
        {useExternalStylesheet ? <link rel="stylesheet" href={themeStylesheetHref} /> : null}
        <div
          data-cos-theme-scope="storefront"
          style={
            useNoncedStyleTag || useExternalStylesheet ? undefined : resolvedTheme.cssVariables
          }
          data-layout-preset={resolvedTheme.layoutPreset}
          className="flex min-h-screen flex-col bg-canvas text-ink"
        >
          <a
            href="#main-content"
            className="sr-only focus:not-sr-only focus:fixed focus:left-4 focus:top-4 focus:z-50 focus:rounded-[6px] focus:bg-surface focus:px-4 focus:py-2 focus:text-sm focus:font-medium focus:text-ink focus:shadow-md focus:outline-2 focus:outline-offset-2 focus:outline-focus"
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
          <CartDrawer />
        </div>
      </CartProvider>
    </ShopperSessionProvider>
  );
}
