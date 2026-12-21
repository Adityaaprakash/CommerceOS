import { render } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { StorefrontLayout } from "../components/layout/StorefrontLayout";
import {
  applyStorefrontPageSecurityHeaders,
  buildStorefrontCsp,
  generateCspNonce,
  isHttpsRequest,
  resolvePageStyleDelivery,
} from "../lib/security/csp";

const TEST_CONFIG: StorefrontConfigResponse = {
  merchant: {
    slug: "kitroom",
    displayName: "Kitroom",
  },
  theme: {
    id: "1",
    presetCode: "EDITORIAL_DEFAULT",
    revision: 1,
    settings: {
      brandName: "Kitroom",
      accentColor: "#0F4C5C",
      onAccentColor: "#FFFFFF",
      fontPreset: "GEIST",
      layoutPreset: "EDITORIAL",
      navigation: [{ label: "Shop", href: "/products" }],
    },
  },
  publishedPageSlugs: [],
  categories: [],
  filterableAttributes: [],
};

describe("Storefront CSP, security headers, and nonced theme styling (8A.6)", () => {
  it("generates unique unpredictable nonces per request", () => {
    const first = generateCspNonce();
    const second = generateCspNonce();
    expect(first).not.toBe(second);
    expect(first.length).toBeGreaterThanOrEqual(20);
  });

  it("builds strict production CSP without unsafe-inline, unsafe-eval, or wildcards", () => {
    const nonce = "testNonceValue123456==";
    const prodHttpCsp = buildStorefrontCsp({ nonce, isDev: false, isHttps: false });
    expect(prodHttpCsp).toContain(`script-src 'self' 'nonce-${nonce}' 'strict-dynamic'`);
    expect(prodHttpCsp).toContain(`style-src 'self' 'nonce-${nonce}'`);
    expect(prodHttpCsp).toContain("object-src 'none'");
    expect(prodHttpCsp).toContain("base-uri 'self'");
    expect(prodHttpCsp).toContain("form-action 'self'");
    expect(prodHttpCsp).toContain("frame-ancestors 'none'");
    expect(prodHttpCsp).toContain("connect-src 'self'");
    expect(prodHttpCsp).not.toContain("'unsafe-inline'");
    expect(prodHttpCsp).not.toContain("'unsafe-eval'");
    expect(prodHttpCsp).not.toContain("razorpay");
    expect(prodHttpCsp).not.toContain("upgrade-insecure-requests");

    const prodHttpsCsp = buildStorefrontCsp({ nonce, isDev: false, isHttps: true });
    expect(prodHttpsCsp).toContain("upgrade-insecure-requests");

    const devCsp = buildStorefrontCsp({ nonce, isDev: true, isHttps: false });
    expect(devCsp).toContain("'unsafe-eval'");
    expect(devCsp).not.toContain("'unsafe-inline'");

    // Checkout-scoped Razorpay CSP adds strictly pinned Razorpay origins without wildcards or unsafe-inline
    const checkoutProdCsp = buildStorefrontCsp({
      nonce,
      isDev: false,
      isHttps: true,
      allowRazorpayCheckout: true,
    });
    expect(checkoutProdCsp).toContain(
      `script-src 'self' 'nonce-${nonce}' 'strict-dynamic' https://checkout.razorpay.com`,
    );
    expect(checkoutProdCsp).toContain(
      "frame-src 'self' https://api.razorpay.com https://checkout.razorpay.com",
    );
    expect(checkoutProdCsp).toContain(
      "connect-src 'self' https://api.razorpay.com https://lumberjack.razorpay.com https://checkout.razorpay.com",
    );
    expect(checkoutProdCsp).not.toContain("'unsafe-inline'");
    expect(checkoutProdCsp).not.toContain("'unsafe-eval'");
    expect(checkoutProdCsp).not.toContain("*.razorpay.com");
  });

  it("applies hardened security and no-store headers and HSTS strictly on prod HTTPS", () => {
    const headers = new Headers();
    applyStorefrontPageSecurityHeaders(headers, {
      nonce: "testNonceValue123456==",
      isDev: false,
      isHttps: true,
      isNoIndex: true,
    });

    expect(headers.get("X-Content-Type-Options")).toBe("nosniff");
    expect(headers.get("Referrer-Policy")).toBe("strict-origin-when-cross-origin");
    expect(headers.get("Permissions-Policy")).toContain("camera=()");
    expect(headers.get("X-Frame-Options")).toBe("DENY");
    expect(headers.get("Cross-Origin-Opener-Policy")).toBe("same-origin");
    expect(headers.get("Cross-Origin-Resource-Policy")).toBe("same-origin");
    expect(headers.get("Cache-Control")).toBe("no-store, private, max-age=0");
    expect(headers.get("Pragma")).toBe("no-cache");
    expect(headers.get("Vary")).toBe("Host, Cookie");
    expect(headers.get("Strict-Transport-Security")).toBe("max-age=31536000; includeSubDomains");
    expect(headers.get("X-Robots-Tag")).toBe("noindex, nofollow");

    const httpHeaders = new Headers();
    applyStorefrontPageSecurityHeaders(httpHeaders, {
      nonce: "testNonceValue123456==",
      isDev: false,
      isHttps: false,
    });
    expect(httpHeaders.get("Strict-Transport-Security")).toBeNull();
    expect(isHttpsRequest(new Headers({ "x-forwarded-proto": "https" }))).toBe(true);
    expect(isHttpsRequest(new Headers({ "x-forwarded-proto": "http" }), "https:")).toBe(false);
  });

  it("renders tenant theme CSS variables inside a nonced style tag when cspNonce is supplied", () => {
    const { container } = render(
      <StorefrontLayout config={TEST_CONFIG} cspNonce="noncedTheme123456==">
        <div>Content</div>
      </StorefrontLayout>,
    );

    const styleEl = container.querySelector("style[nonce='noncedTheme123456==']");
    expect(styleEl).not.toBeNull();
    expect(styleEl?.textContent).toContain("--cos-accent:#0F4C5C;");
    expect(styleEl?.textContent).toContain("--cos-on-accent:#FFFFFF;");

    const scopeEl = container.querySelector("[data-cos-theme-scope='storefront']");
    expect(scopeEl).not.toBeNull();
    expect(scopeEl?.getAttribute("style")).toBeNull();
  });

  it("uses external self-origin theme stylesheet for runtime page delivery to avoid CSP nonce mismatches", () => {
    const documentDelivery = resolvePageStyleDelivery(
      new Headers({ "x-nonce": "docNonce123456==" }),
    );
    expect(documentDelivery).toEqual({
      cspNonce: undefined,
      themeStylesheetHref: "/storefront-theme.css",
    });

    const rscDelivery = resolvePageStyleDelivery(
      new Headers({ "x-nonce": "rscNonce999999==", "x-cos-navigation": "rsc" }),
    );
    expect(rscDelivery).toEqual({
      cspNonce: undefined,
      themeStylesheetHref: "/storefront-theme.css",
    });

    const { container } = render(
      <StorefrontLayout
        config={TEST_CONFIG}
        cspNonce={rscDelivery.cspNonce}
        themeStylesheetHref={rscDelivery.themeStylesheetHref}
      >
        <div>Content</div>
      </StorefrontLayout>,
    );

    expect(container.querySelector("style")).toBeNull();
    const linkEl = container.querySelector("link[rel='stylesheet']");
    expect(linkEl).not.toBeNull();
    expect(linkEl?.getAttribute("href")).toBe("/storefront-theme.css");
    const scopeEl = container.querySelector("[data-cos-theme-scope='storefront']");
    expect(scopeEl?.getAttribute("style")).toBeNull();
  });
});
