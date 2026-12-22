// @vitest-environment node
import { NextRequest } from "next/server";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type {
  PublicCollectionPage,
  PublicProductPage,
  StorefrontConfigResponse,
  StorefrontPageResponse,
} from "@commerceos/api-client";

const {
  mockHeaders,
  mockNotFound,
  mockBootstrap,
  mockSignedGet,
  mockFetchPage,
  mockFetchContentPage,
  mockFetchCollectionDetail,
  mockFetchProductDetail,
} = vi.hoisted(() => ({
  mockHeaders: vi.fn<() => Promise<Headers>>(),
  mockNotFound: vi.fn(() => {
    throw new Error("NEXT_NOT_FOUND");
  }),
  mockBootstrap: vi.fn(),
  mockSignedGet: vi.fn(),
  mockFetchPage: vi.fn(),
  mockFetchContentPage: vi.fn(),
  mockFetchCollectionDetail: vi.fn(),
  mockFetchProductDetail: vi.fn(),
}));

vi.mock("next/headers", () => ({
  headers: mockHeaders,
}));

vi.mock("next/navigation", () => ({
  notFound: mockNotFound,
}));

vi.mock("../lib/tenant/bootstrap", () => ({
  resolveStorefrontBootstrap: mockBootstrap,
}));

vi.mock("../lib/storefront/request-helper", () => ({
  signedStorefrontGet: mockSignedGet,
}));

vi.mock("../lib/storefront/content", () => ({
  fetchPublishedStorefrontPage: mockFetchPage,
  fetchStorefrontHomepage: vi.fn(),
}));

vi.mock("../lib/storefront/pages", () => ({
  fetchStorefrontContentPage: mockFetchContentPage,
}));

vi.mock("../lib/storefront/collections", () => ({
  fetchPublishedCollections: vi.fn(),
  fetchPublishedCollectionDetail: mockFetchCollectionDetail,
}));

vi.mock("../lib/storefront/product-detail", () => ({
  fetchPublishedProductDetail: mockFetchProductDetail,
}));

import { generateMetadata as generateHomeMetadata } from "../app/page";
import { generateMetadata as generateProductsMetadata } from "../app/products/page";
import { generateMetadata as generateProductDetailMetadata } from "../app/products/[slug]/page";
import { generateMetadata as generateCollectionsMetadata } from "../app/collections/page";
import { generateMetadata as generateCollectionDetailMetadata } from "../app/collections/[slug]/page";
import { generateMetadata as generateContentPageMetadata } from "../app/pages/[slug]/page";
import { GET as getSitemapXml } from "../app/sitemap.xml/route";
import { GET as getRobotsTxt } from "../app/robots.txt/route";
import { loadServerStorefrontEnv } from "../lib/config/env.server";
import { buildCanonicalUrl, resolveTrustedCanonicalOrigin } from "../lib/seo/canonical";
import {
  resolveMiddlewareRobotsTag,
  resolvePublicIndexingAllowedFromEnv,
} from "../lib/seo/indexing-policy";
import { renderSitemapIndexXml } from "../lib/seo/sitemap";

const VALID_HMAC = Buffer.alloc(32, 9).toString("base64");

const KITROOM_CONFIG: StorefrontConfigResponse = {
  merchant: {
    slug: "kitroom",
    displayName: "Kitroom Sports",
    legalName: "Kitroom Apparel Pvt Ltd",
    supportEmail: "support@kitroom.example",
  },
  theme: {
    id: "00000000-0000-0000-0000-000000000011",
    presetCode: "EDITORIAL_DEFAULT",
    revision: 3,
    publishedAt: "2026-12-10T08:00:00Z",
    settings: {
      brandName: "Kitroom Apparel",
      accentColor: "#171717",
      onAccentColor: "#FFFFFF",
      fontPreset: "GEIST",
      layoutPreset: "EDITORIAL",
      navigation: [
        { label: "Catalog", href: "/products" },
        { label: "Collections", href: "/collections" },
      ],
      footer: {
        tagline: "Engineered technical apparel for matchday and training.",
        showPolicyLinks: true,
      },
    },
  },
  publishedPageSlugs: ["home", "about", "privacy-policy"],
  categories: [],
  filterableAttributes: [],
};

const LOOMCRAFT_CONFIG: StorefrontConfigResponse = {
  merchant: {
    slug: "loomcraft",
    displayName: "Loomcraft Goods",
    legalName: "Loomcraft Textiles LLP",
    supportEmail: "care@loomcraft.example",
  },
  theme: {
    id: "00000000-0000-0000-0000-000000000022",
    presetCode: "EDITORIAL_DEFAULT",
    revision: 2,
    publishedAt: "2026-12-11T09:30:00Z",
    settings: {
      brandName: "Loomcraft Goods",
      accentColor: "#0F4C5C",
      onAccentColor: "#FFFFFF",
      fontPreset: "MANROPE",
      layoutPreset: "EDITORIAL",
      navigation: [],
      footer: {
        tagline: "Small-batch handloom home textiles.",
        showPolicyLinks: true,
      },
    },
  },
  publishedPageSlugs: ["home", "shipping-policy"],
  categories: [],
  filterableAttributes: [],
};

describe("Phase 8G.1 SEO metadata, canonical URLs, dynamic sitemap, robots & indexing policy", () => {
  const originalEnv = { ...process.env };

  beforeEach(() => {
    vi.clearAllMocks();
    process.env = {
      ...originalEnv,
      NODE_ENV: "production",
      STOREFRONT_BACKEND_ORIGIN: "http://127.0.0.1:8080",
      COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: VALID_HMAC,
      COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.local",
      STOREFRONT_TRUST_FORWARDED_HOST: "false",
    };
    delete process.env.STOREFRONT_DEPLOYMENT_ENV;
    delete process.env.STOREFRONT_PUBLIC_INDEXING;
    delete process.env.VERCEL_ENV;
  });

  it("G01/G02: generates independent tenant-branded homepage metadata and canonical URLs for Kitroom and Loomcraft", async () => {
    mockHeaders.mockResolvedValueOnce(
      new Headers({
        host: "kitroom.commerceos.local",
        "x-forwarded-host": "attacker.evil.example",
        forwarded: "host=attacker.evil.example;proto=http",
      }),
    );
    mockBootstrap.mockResolvedValueOnce({
      status: "PUBLISHED",
      host: "kitroom.commerceos.local",
      port: null,
      config: KITROOM_CONFIG,
    });
    mockFetchPage.mockResolvedValueOnce({
      status: "OK",
      page: {
        id: "p-home",
        slug: "home",
        title: "Home",
        seo: {
          title: "Kitroom Apparel — Matchday & Training Technical Wear",
          description: "Official Kitroom Apparel storefront for technical kits and outerwear.",
        },
        publishedAt: "2026-12-12T10:00:00Z",
      } satisfies StorefrontPageResponse,
    });

    const kitMeta = await generateHomeMetadata({});
    expect(kitMeta.title).toEqual({
      absolute: "Kitroom Apparel — Matchday & Training Technical Wear",
    });
    expect(kitMeta.description).toBe(
      "Official Kitroom Apparel storefront for technical kits and outerwear.",
    );
    expect(kitMeta.alternates?.canonical).toBe("https://kitroom.commerceos.local/");
    expect(kitMeta.robots).toEqual({ index: true, follow: true });

    // Loomcraft independent homepage fallback when pages/home has no custom SEO override
    mockHeaders.mockResolvedValueOnce(new Headers({ host: "loomcraft.commerceos.local" }));
    mockBootstrap.mockResolvedValueOnce({
      status: "PUBLISHED",
      host: "loomcraft.commerceos.local",
      port: null,
      config: LOOMCRAFT_CONFIG,
    });
    mockFetchPage.mockResolvedValueOnce({
      status: "OK",
      page: {
        id: "p-loom-home",
        slug: "home",
        title: "Welcome",
      } satisfies StorefrontPageResponse,
    });

    const loomMeta = await generateHomeMetadata({});
    expect(loomMeta.title).toEqual({
      absolute: "Loomcraft Goods — Small-batch handloom home textiles.",
    });
    expect(loomMeta.description).toBe("Small-batch handloom home textiles.");
    expect(loomMeta.alternates?.canonical).toBe("https://loomcraft.commerceos.local/");
    expect(loomMeta.robots).toEqual({ index: true, follow: true });
  });

  it("G03/G04/G05/G06/G09: strips tracking and variant UI params from canonical URLs across product, collection and content pages", async () => {
    mockHeaders.mockResolvedValue(new Headers({ host: "kitroom.commerceos.local" }));
    mockBootstrap.mockResolvedValue({
      status: "PUBLISHED",
      host: "kitroom.commerceos.local",
      port: null,
      config: KITROOM_CONFIG,
    });

    mockFetchProductDetail.mockResolvedValueOnce({
      status: "OK",
      product: {
        id: "prod-1",
        slug: "meridian-track-shell-jacket",
        href: "/products/meridian-track-shell-jacket",
        title: "Meridian Track Shell Jacket",
        description: "Lightweight storm-resistant training shell.",
        descriptionDocument: {
          blocks: [
            {
              type: "paragraph",
              children: [
                {
                  type: "text",
                  value: "Lightweight storm-resistant training shell with taped seams.",
                },
              ],
            },
          ],
        },
        anyVariantInStock: true,
      },
    });

    const pdpMeta = await generateProductDetailMetadata({
      params: Promise.resolve({ slug: "meridian-track-shell-jacket" }),
      searchParams: Promise.resolve({
        sku: "KR-MTSJ-M",
        utm_source: "instagram",
        gclid: "test-click-id",
      }),
    });
    expect(pdpMeta.title).toEqual({
      absolute: "Meridian Track Shell Jacket | Kitroom Apparel",
    });
    expect(pdpMeta.description).toBe(
      "Lightweight storm-resistant training shell with taped seams.",
    );
    expect(pdpMeta.alternates?.canonical).toBe(
      "https://kitroom.commerceos.local/products/meridian-track-shell-jacket",
    );
    expect(pdpMeta.robots).toEqual({ index: true, follow: true });

    mockFetchCollectionDetail.mockResolvedValueOnce({
      status: "OK",
      collection: {
        id: "col-1",
        slug: "matchday-essentials",
        href: "/collections/matchday-essentials",
        title: "Matchday Essentials",
        description: "Core matchday kits and warm-up layers.",
      },
      products: [],
      nextCursor: null,
      hasMore: false,
    });

    const colMeta = await generateCollectionDetailMetadata({
      params: Promise.resolve({ slug: "matchday-essentials" }),
      searchParams: Promise.resolve({ utm_campaign: "launch", fbclid: "fb-123" }),
    });
    expect(colMeta.title).toEqual({ absolute: "Matchday Essentials | Kitroom Apparel" });
    expect(colMeta.alternates?.canonical).toBe(
      "https://kitroom.commerceos.local/collections/matchday-essentials",
    );
    expect(colMeta.robots).toEqual({ index: true, follow: true });

    mockFetchContentPage.mockResolvedValueOnce({
      status: "OK",
      page: {
        id: "pg-1",
        slug: "privacy-policy",
        title: "Privacy Policy",
        brandName: "Kitroom Apparel",
        seoTitle: null,
        seoDescription: null,
        publishedAt: "2026-12-10T08:00:00Z",
        richText: {
          blocks: [
            {
              type: "paragraph",
              children: [
                {
                  type: "text",
                  value: "How Kitroom Apparel protects shopper personal data under DPDP.",
                },
              ],
            },
          ],
        },
        heroSection: null,
        trustItems: [],
        disclosures: {
          slug: "kitroom",
          displayName: "Kitroom Apparel",
          legalName: null,
          supportEmail: null,
          supportPhone: null,
          grievanceOfficerName: null,
          grievanceOfficerContact: null,
        },
        showDisclosureSummary: true,
      },
    });

    const pageMeta = await generateContentPageMetadata({
      params: Promise.resolve({ slug: "privacy-policy" }),
      searchParams: Promise.resolve({ ref: "footer" }),
    });
    expect(pageMeta.title).toEqual({ absolute: "Privacy Policy | Kitroom Apparel" });
    expect(pageMeta.description).toBe(
      "How Kitroom Apparel protects shopper personal data under DPDP.",
    );
    expect(pageMeta.alternates?.canonical).toBe(
      "https://kitroom.commerceos.local/pages/privacy-policy",
    );
    expect(pageMeta.robots).toEqual({ index: true, follow: true });
  });

  it("G06/G07: pins https canonicals in production and rejects spoofed or unpublished hosts with notFound", async () => {
    const env = loadServerStorefrontEnv(process.env);
    // Attempted downgrade via spoofed X-Forwarded-Proto: http on standard port is ignored in production
    const origin = resolveTrustedCanonicalOrigin({
      bootstrap: {
        status: "PUBLISHED",
        host: "kitroom.commerceos.local",
        port: null,
        config: KITROOM_CONFIG,
      },
      env,
      requestHeaders: new Headers({
        host: "kitroom.commerceos.local",
        "x-forwarded-proto": "http",
      }),
    });
    expect(origin).toBe("https://kitroom.commerceos.local");
    expect(
      buildCanonicalUrl(origin, "/products/meridian-track-shell-jacket/?token=secret#frag"),
    ).toBe("https://kitroom.commerceos.local/products/meridian-track-shell-jacket");

    mockHeaders.mockResolvedValueOnce(
      new Headers({ host: "spoofed.commerceos.local", "x-tenant-id": "victim-tenant" }),
    );
    mockBootstrap.mockResolvedValueOnce({
      status: "UNAVAILABLE",
      reason: "TENANT_OVERRIDE_REJECTED",
    });

    await expect(generateHomeMetadata({})).rejects.toThrow("NEXT_NOT_FOUND");
  });

  it("G08/G09: marks search, filter, sort, and cursor URLs noindex,follow and omits canonical to prevent cursor leakage", async () => {
    mockHeaders.mockResolvedValue(new Headers({ host: "kitroom.commerceos.local" }));
    mockBootstrap.mockResolvedValue({
      status: "PUBLISHED",
      host: "kitroom.commerceos.local",
      port: null,
      config: KITROOM_CONFIG,
    });

    const cleanCatalog = await generateProductsMetadata({
      searchParams: Promise.resolve({ utm_source: "email" }),
    });
    expect(cleanCatalog.robots).toEqual({ index: true, follow: true });
    expect(cleanCatalog.alternates?.canonical).toBe("https://kitroom.commerceos.local/products");

    const searchMeta = await generateProductsMetadata({
      searchParams: Promise.resolve({ q: "track jacket" }),
    });
    expect(searchMeta.title).toEqual({
      absolute: "Search: track jacket | Kitroom Apparel",
    });
    expect(searchMeta.robots).toEqual({ index: false, follow: true });
    expect(searchMeta.alternates).toBeUndefined();

    const cursorMeta = await generateProductsMetadata({
      searchParams: Promise.resolve({ cursor: "eyJ0ZW5hbnRJZCI6ImhpbWFjIn0" }),
    });
    expect(cursorMeta.robots).toEqual({ index: false, follow: true });
    expect(cursorMeta.alternates).toBeUndefined();

    const filteredCol = await generateCollectionsMetadata({
      searchParams: Promise.resolve({ cursor: "col-cursor-2" }),
    });
    expect(filteredCol.robots).toEqual({ index: false, follow: true });
    expect(filteredCol.alternates).toBeUndefined();
  });

  it("G10/G11/G12/G13/G17: enumerates all cursor-paginated published products/collections/pages into tenant-isolated sitemap.xml and fails closed on upstream outage", async () => {
    mockBootstrap.mockResolvedValueOnce({
      status: "PUBLISHED",
      host: "kitroom.commerceos.local",
      port: null,
      config: KITROOM_CONFIG,
    });

    mockFetchPage.mockImplementation(async (_ctx: unknown, slug: string) => {
      if (slug === "home") {
        return {
          status: "OK",
          page: { id: "h1", slug: "home", title: "Home", publishedAt: "2026-12-10T08:00:00Z" },
        };
      }
      if (slug === "about") {
        return {
          status: "OK",
          page: { id: "p1", slug: "about", title: "About", publishedAt: "2026-12-11T12:00:00Z" },
        };
      }
      // Simulate privacy-policy unpublished/draft -> NOT_FOUND -> excluded from sitemap!
      return { status: "NOT_FOUND" };
    });

    mockSignedGet.mockImplementation(
      async (_ctx: unknown, uriPath: string, queryString?: string) => {
        if (uriPath === "/api/v1/storefront/collections") {
          const params = new URLSearchParams(queryString);
          if (!params.get("cursor")) {
            return {
              ok: true,
              response: {
                data: {
                  items: [
                    {
                      id: "c1",
                      slug: "matchday-essentials",
                      title: "Matchday",
                      publishedAt: "2026-12-09T00:00:00Z",
                    },
                  ],
                  hasMore: true,
                  nextCursor: "col-page-2",
                } satisfies PublicCollectionPage,
              },
            };
          }
          return {
            ok: true,
            response: {
              data: {
                items: [
                  {
                    id: "c2",
                    slug: "training-outerwear",
                    title: "Outerwear",
                    publishedAt: "2026-12-12T00:00:00Z",
                  },
                ],
                hasMore: false,
                nextCursor: undefined,
              } satisfies PublicCollectionPage,
            },
          };
        }

        if (uriPath === "/api/v1/storefront/products") {
          const params = new URLSearchParams(queryString);
          if (!params.get("cursor")) {
            return {
              ok: true,
              response: {
                data: {
                  items: [
                    {
                      id: "pr1",
                      slug: "meridian-track-shell-jacket",
                      title: "Jacket",
                      publishedAt: "2026-12-14T15:30:00Z",
                    },
                  ],
                  hasMore: true,
                  nextCursor: "prod-page-2",
                } satisfies PublicProductPage,
              },
            };
          }
          return {
            ok: true,
            response: {
              data: {
                items: [
                  {
                    id: "pr2",
                    slug: "apex-match-jersey",
                    title: "Jersey",
                    // Missing publishedAt -> must omit <lastmod> rather than fabricating new Date()
                  },
                ],
                hasMore: false,
                nextCursor: undefined,
              } satisfies PublicProductPage,
            },
          };
        }

        throw new Error(`Unexpected path: ${uriPath}`);
      },
    );

    const req = new NextRequest("https://kitroom.commerceos.local/sitemap.xml", {
      headers: { host: "kitroom.commerceos.local" },
    });
    const res = await getSitemapXml(req);
    expect(res.status).toBe(200);
    expect(res.headers.get("content-type")).toContain("application/xml");
    expect(res.headers.get("vary")).toBe("Host");
    expect(res.headers.get("x-robots-tag")).toBeNull();

    const xml = await res.text();
    expect(xml).toContain("<loc>https://kitroom.commerceos.local/</loc>");
    expect(xml).toContain("<loc>https://kitroom.commerceos.local/products</loc>");
    expect(xml).toContain("<loc>https://kitroom.commerceos.local/collections</loc>");
    expect(xml).toContain(
      "<loc>https://kitroom.commerceos.local/collections/matchday-essentials</loc>",
    );
    expect(xml).toContain(
      "<loc>https://kitroom.commerceos.local/collections/training-outerwear</loc>",
    );
    expect(xml).toContain(
      "<loc>https://kitroom.commerceos.local/products/meridian-track-shell-jacket</loc>",
    );
    expect(xml).toContain("<loc>https://kitroom.commerceos.local/products/apex-match-jersey</loc>");
    expect(xml).toContain("<loc>https://kitroom.commerceos.local/pages/about</loc>");
    expect(xml).toContain("<lastmod>2026-12-14T15:30:00.000Z</lastmod>");

    // Excludes unpublished page, /pages/home, private routes, and Loomcraft hosts
    expect(xml).not.toContain("/pages/privacy-policy");
    expect(xml).not.toContain("/pages/home");
    expect(xml).not.toContain("/account");
    expect(xml).not.toContain("/auth");
    expect(xml).not.toContain("/cart");
    expect(xml).not.toContain("/checkout");
    expect(xml).not.toContain("/track");
    expect(xml).not.toContain("/dev");
    expect(xml).not.toContain("loomcraft");

    // Verify apex-match-jersey block has no fabricated <lastmod>
    const apexBlock = xml.split("<url>").find((b) => b.includes("apex-match-jersey")) ?? "";
    expect(apexBlock).not.toContain("<lastmod>");

    // Verify sitemap index sharding helper
    const indexXml = renderSitemapIndexXml(
      "https://kitroom.commerceos.local",
      2,
      "2026-12-14T15:30:00.000Z",
    );
    expect(indexXml).toContain("<sitemapindex");
    expect(indexXml).toContain("https://kitroom.commerceos.local/sitemap.xml?part=1");
    expect(indexXml).toContain("https://kitroom.commerceos.local/sitemap.xml?part=2");

    // Mid-pagination backend failure fails closed with 503 instead of serving truncated XML
    mockBootstrap.mockResolvedValueOnce({
      status: "PUBLISHED",
      host: "kitroom.commerceos.local",
      port: null,
      config: KITROOM_CONFIG,
    });
    mockFetchPage.mockResolvedValue({ status: "OK", page: { id: "h", slug: "home", title: "H" } });
    mockSignedGet.mockRejectedValueOnce(new Error("Backend timeout"));
    const outageRes = await getSitemapXml(req);
    expect(outageRes.status).toBe(503);
    expect(outageRes.headers.get("cache-control")).toContain("no-store");
  });

  it("G14/G15/G16/G18: enforces robots.txt, X-Robots-Tag middleware policies, and preview/development indexing protection", async () => {
    // Production published tenant robots.txt
    mockBootstrap.mockResolvedValueOnce({
      status: "PUBLISHED",
      host: "loomcraft.commerceos.local",
      port: null,
      config: LOOMCRAFT_CONFIG,
    });
    const prodRobotsRes = await getRobotsTxt(
      new NextRequest("https://loomcraft.commerceos.local/robots.txt", {
        headers: { host: "loomcraft.commerceos.local" },
      }),
    );
    expect(prodRobotsRes.status).toBe(200);
    expect(prodRobotsRes.headers.get("vary")).toBe("Host");
    const prodRobots = await prodRobotsRes.text();
    expect(prodRobots).toContain("Allow: /api/v1/storefront/media/");
    expect(prodRobots).toContain("Disallow: /api/");
    expect(prodRobots).toContain("Disallow: /account");
    expect(prodRobots).toContain("Disallow: /auth");
    expect(prodRobots).toContain("Disallow: /cart");
    expect(prodRobots).toContain("Disallow: /checkout");
    expect(prodRobots).toContain("Disallow: /track");
    expect(prodRobots).toContain("Disallow: /dev/");
    expect(prodRobots).toContain("Sitemap: https://loomcraft.commerceos.local/sitemap.xml");
    expect(prodRobots).not.toContain("127.0.0.1");
    expect(prodRobots).not.toContain("kitroom");

    // Middleware X-Robots-Tag policy in indexable production
    expect(
      resolveMiddlewareRobotsTag({
        pathname: "/",
        searchParams: new URLSearchParams("utm_source=newsletter"),
        allowPublicIndexing: true,
      }),
    ).toBeNull();
    expect(
      resolveMiddlewareRobotsTag({
        pathname: "/products/meridian-track-shell-jacket",
        searchParams: new URLSearchParams("sku=KR-1"),
        allowPublicIndexing: true,
      }),
    ).toBeNull();
    expect(
      resolveMiddlewareRobotsTag({
        pathname: "/products",
        searchParams: new URLSearchParams("q=shirt"),
        allowPublicIndexing: true,
      }),
    ).toBe("noindex, follow");
    for (const privatePath of [
      "/cart",
      "/checkout",
      "/checkout/confirmation",
      "/account",
      "/account/orders",
      "/account/privacy",
      "/auth/login",
      "/auth/reset-password",
      "/track",
      "/dev/ui-preview",
      "/pages/home",
      "/nonexistent/deep/path",
    ]) {
      expect(
        resolveMiddlewareRobotsTag({
          pathname: privatePath,
          allowPublicIndexing: true,
        }),
      ).toBe("noindex, nofollow");
    }

    // G18: Preview & development deployments force noindex,nofollow everywhere and Disallow: / in robots.txt
    expect(
      resolvePublicIndexingAllowedFromEnv({
        NODE_ENV: "production",
        STOREFRONT_DEPLOYMENT_ENV: "preview",
        STOREFRONT_PUBLIC_INDEXING: "true",
      }),
    ).toBe(false);
    expect(
      resolvePublicIndexingAllowedFromEnv({
        NODE_ENV: "development",
      }),
    ).toBe(false);

    process.env.STOREFRONT_DEPLOYMENT_ENV = "preview";
    mockBootstrap.mockResolvedValueOnce({
      status: "PUBLISHED",
      host: "loomcraft.commerceos.local",
      port: null,
      config: LOOMCRAFT_CONFIG,
    });
    const previewRobotsRes = await getRobotsTxt(
      new NextRequest("https://loomcraft.commerceos.local/robots.txt", {
        headers: { host: "loomcraft.commerceos.local" },
      }),
    );
    expect(previewRobotsRes.status).toBe(200);
    expect(previewRobotsRes.headers.get("x-robots-tag")).toBe("noindex, nofollow");
    expect(await previewRobotsRes.text()).toBe("User-agent: *\nDisallow: /\n");

    // Unavailable host returns Disallow: / on robots.txt and 404 on sitemap.xml
    mockBootstrap.mockResolvedValueOnce({
      status: "UNAVAILABLE",
      reason: "UNKNOWN_OR_UNPUBLISHED",
    });
    const unavailRobots = await getRobotsTxt(
      new NextRequest("https://unknown.commerceos.local/robots.txt", {
        headers: { host: "unknown.commerceos.local" },
      }),
    );
    expect(unavailRobots.status).toBe(200);
    expect(await unavailRobots.text()).toBe("User-agent: *\nDisallow: /\n");

    mockBootstrap.mockResolvedValueOnce({
      status: "UNAVAILABLE",
      reason: "UNKNOWN_OR_UNPUBLISHED",
    });
    const unavailSitemap = await getSitemapXml(
      new NextRequest("https://unknown.commerceos.local/sitemap.xml", {
        headers: { host: "unknown.commerceos.local" },
      }),
    );
    expect(unavailSitemap.status).toBe(404);
  });
});
