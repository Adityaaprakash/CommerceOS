// @vitest-environment node
import { describe, expect, it, vi } from "vitest";
import {
  applyPreviewSecurityHeaders,
  extractPreviewTokenFromCookies,
  isValidPreviewTokenShape,
  resolveStorefrontPreview,
} from "../lib/preview/preview-session";
import { resolveMiddlewareRobotsTag } from "../lib/seo/indexing-policy";
import { buildTenantRobotsTxt } from "../lib/seo/sitemap";

describe("Phase 10B.4 — Signed draft preview helpers, SEO exclusion & security headers", () => {
  it("always marks /preview routes as noindex, nofollow and disallows /preview in robots.txt", () => {
    expect(
      resolveMiddlewareRobotsTag({
        pathname: "/preview",
        allowPublicIndexing: true,
      }),
    ).toBe("noindex, nofollow");
    expect(
      resolveMiddlewareRobotsTag({
        pathname: "/preview/pages/about",
        allowPublicIndexing: true,
      }),
    ).toBe("noindex, nofollow");
    const robots = buildTenantRobotsTxt({
      trustedOrigin: "https://kitroom.commerceos.example",
      allowPublicIndexing: true,
      isPublishedTenant: true,
    });
    expect(robots).toContain("Disallow: /preview");
  });

  it("extracts preview cookie preferring __Host- variant and applies strict non-cacheable headers", () => {
    const h = new Headers({
      cookie: "cos_preview=http_tok_123456789012; __Host-cos_preview=https_tok_123456789012",
    });
    expect(extractPreviewTokenFromCookies(h)).toBe("https_tok_123456789012");

    const resHeaders = new Headers();
    applyPreviewSecurityHeaders(resHeaders);
    expect(resHeaders.get("Cache-Control")).toBe("private, no-store, max-age=0");
    expect(resHeaders.get("X-Robots-Tag")).toBe("noindex, nofollow");
    expect(resHeaders.get("Referrer-Policy")).toBe("no-referrer");
    expect(resHeaders.get("Vary")).toBe("Host, Cookie");
  });

  it("fails closed on missing/malformed tokens without calling backend and classifies 409 superseded", async () => {
    const fetchSpy = vi.fn();
    expect(isValidPreviewTokenShape("bad token!")).toBe(false);
    const missing = await resolveStorefrontPreview({
      headers: new Headers({ host: "kitroom.commerceos.local:3125" }),
      token: "short",
      fetchImpl: fetchSpy as unknown as typeof fetch,
    });
    expect(missing.ok).toBe(false);
    expect(fetchSpy).not.toHaveBeenCalled();

    const secret = Buffer.alloc(32, 7).toString("base64");
    const syntheticToken = ["v1", "syntheticPayload", "0".repeat(32)].join(".");
    const superseded = await resolveStorefrontPreview({
      headers: new Headers({ host: "kitroom.commerceos.local:3125" }),
      token: syntheticToken,
      env: {
        nodeEnv: "test",
        backendOrigin: "http://127.0.0.1:18080",
        internalHmacSecret: secret,
        baseDomain: "commerceos.local",
        trustForwardedHost: false,
        trustedProxyHosts: [],
        requestTimeoutMs: 2000,
      },
      fetchImpl: (async () =>
        new Response(JSON.stringify({ code: "CONFLICT", detail: "Superseded" }), {
          status: 409,
          headers: { "Content-Type": "application/problem+json" },
        })) as unknown as typeof fetch,
    });
    expect(superseded.ok).toBe(false);
    if (!superseded.ok) {
      expect(superseded.reason).toBe("SUPERSEDED");
      expect(superseded.status).toBe(409);
    }
  });
});
