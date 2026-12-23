// @vitest-environment node
import * as React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { PublicProductAddon, StorefrontConfigResponse } from "@commerceos/api-client";

const { mockHeaders, mockNotFound, mockBootstrap, mockFetchCollectionDetail, mockFetchProduct } =
  vi.hoisted(() => ({
    mockHeaders: vi.fn<() => Promise<Headers>>(),
    mockNotFound: vi.fn(() => {
      throw new Error("NEXT_NOT_FOUND");
    }),
    mockBootstrap: vi.fn(),
    mockFetchCollectionDetail: vi.fn(),
    mockFetchProduct: vi.fn(),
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

vi.mock("../lib/storefront/collections", () => ({
  fetchPublishedCollections: vi.fn(),
  fetchPublishedCollectionDetail: mockFetchCollectionDetail,
}));

vi.mock("../lib/storefront/product-detail", () => ({
  fetchPublishedProductDetail: mockFetchProduct,
}));

import { generateMetadata as generateCollectionDetailMetadata } from "../app/collections/[slug]/page";
import { generateMetadata as generateProductDetailMetadata } from "../app/products/[slug]/page";
import { JsonLdScript } from "../components/seo/JsonLdScript";
import { extractRequestCspNonce } from "../lib/security/csp";
import {
  buildBreadcrumbJsonLd,
  buildOrganizationJsonLd,
  buildProductJsonLd,
  buildWebSiteJsonLd,
  computeMandatoryAddonFeeMinor,
  formatMinorUnitsDecimal,
  resolveSafePublicMediaImage,
  serializeSafeJsonLd,
} from "../lib/seo/structured-data";
import type { StorefrontMediaModel } from "../lib/storefront/content-types";
import type { ProductDetailModel } from "../lib/storefront/product-detail-types";

const VALID_HMAC = Buffer.alloc(32, 7).toString("base64");
const MEDIA_UUID_1 = "11111111-1111-4111-8111-111111111111";
const MEDIA_UUID_2 = "22222222-2222-4222-8222-222222222222";

const KITROOM_CONFIG: StorefrontConfigResponse = {
  merchant: {
    slug: "kitroom",
    displayName: "Kitroom Sports",
    legalName: "Kitroom Apparel Pvt Ltd",
    supportEmail: "support@kitroom.example",
    supportPhone: "+91 80 4000 1000",
  },
  theme: {
    id: "00000000-0000-0000-0000-000000000011",
    presetCode: "EDITORIAL_DEFAULT",
    revision: 2,
    settings: {
      brandName: "Kitroom Apparel",
      accentColor: "#171717",
      onAccentColor: "#FFFFFF",
      fontPreset: "GEIST",
      layoutPreset: "EDITORIAL",
      navigation: [],
      footer: {
        tagline: "Engineered technical apparel for matchday and training.",
        showPolicyLinks: true,
      },
    },
  },
  publishedPageSlugs: ["home", "about"],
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
    revision: 1,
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
  publishedPageSlugs: ["home"],
  categories: [],
  filterableAttributes: [],
};

function makeProduct(overrides: Partial<ProductDetailModel> = {}): ProductDetailModel {
  return {
    id: "prod-01",
    slug: "meridian-track-shell-jacket",
    href: "/products/meridian-track-shell-jacket",
    title: "Meridian Track Shell Jacket",
    description: "Lightweight storm-resistant training shell.",
    descriptionDocument: {
      blocks: [
        {
          type: "paragraph",
          children: [{ type: "text", value: "Storm-resistant shell with sealed seams." }],
        },
      ],
      truncated: false,
    },
    countryOfOriginCode: "IN",
    countryOfOriginLabel: "India",
    codAllowed: true,
    publishedAt: "2026-12-12T10:00:00Z",
    priceSummary: {
      currency: "INR",
      minAmountMinor: 329900,
      maxAmountMinor: 359950,
      isRange: true,
      compareAtMinor: null,
      formattedPrice: "₹3,299.00",
      formattedCompareAt: null,
    },
    images: [
      {
        mediaId: MEDIA_UUID_1,
        src: `/api/v1/storefront/media/${MEDIA_UUID_1}`,
        alt: "Meridian jacket front view",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        variantId: null,
        sortOrder: 0,
      },
    ],
    variants: [
      {
        id: "var-m",
        sku: "KR-MTSJ-M",
        optionSignature: "size:M",
        price: {
          currency: "INR",
          amountMinor: 329900,
          compareAtMinor: null,
          formattedPrice: "₹3,299.00",
          formattedCompareAt: null,
        },
        weightG: 340,
        options: [
          {
            attributeId: "attr-size",
            attributeCode: "size",
            attributeLabel: "Size",
            attributeValueId: "val-m",
            valueCode: "M",
            valueLabel: "M",
          },
        ],
        inStock: true,
        media: [],
      },
      {
        id: "var-xl",
        sku: "KR-MTSJ-XL",
        optionSignature: "size:XL",
        price: {
          currency: "INR",
          amountMinor: 359950,
          compareAtMinor: null,
          formattedPrice: "₹3,599.50",
          formattedCompareAt: null,
        },
        weightG: 380,
        options: [
          {
            attributeId: "attr-size",
            attributeCode: "size",
            attributeLabel: "Size",
            attributeValueId: "val-xl",
            valueCode: "XL",
            valueLabel: "XL",
          },
        ],
        inStock: false,
        media: [],
      },
    ],
    variantAxes: [],
    categories: [],
    attributes: [],
    sizeGuide: null,
    addons: [],
    anyVariantInStock: true,
    ...overrides,
  };
}

describe("Phase 8G.2 JSON-LD structured data, social metadata & CSP safety", () => {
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

  it("G19/G20/G21/G36: generates isolated Organization and WebSite schemas per tenant without fabricated fields", () => {
    const kitOrg = buildOrganizationJsonLd({
      trustedOrigin: "https://kitroom.commerceos.local",
      config: KITROOM_CONFIG,
    });
    const kitSite = buildWebSiteJsonLd({
      trustedOrigin: "https://kitroom.commerceos.local",
      config: KITROOM_CONFIG,
    });

    expect(kitOrg).toEqual({
      "@context": "https://schema.org",
      "@type": "Organization",
      "@id": "https://kitroom.commerceos.local/#organization",
      name: "Kitroom Apparel",
      url: "https://kitroom.commerceos.local/",
      legalName: "Kitroom Apparel Pvt Ltd",
      email: "support@kitroom.example",
      telephone: "+91 80 4000 1000",
    });
    expect(kitOrg).not.toHaveProperty("logo");
    expect(kitOrg).not.toHaveProperty("sameAs");
    expect(kitOrg).not.toHaveProperty("aggregateRating");
    expect(kitSite).toMatchObject({
      "@type": "WebSite",
      "@id": "https://kitroom.commerceos.local/#website",
      publisher: { "@id": "https://kitroom.commerceos.local/#organization" },
      potentialAction: {
        "@type": "SearchAction",
        target: {
          "@type": "EntryPoint",
          urlTemplate: "https://kitroom.commerceos.local/products?q={search_term_string}",
        },
        "query-input": "required name=search_term_string",
      },
    });

    const loomOrg = buildOrganizationJsonLd({
      trustedOrigin: "https://loomcraft.commerceos.local",
      config: LOOMCRAFT_CONFIG,
    });
    const serialized = JSON.stringify(loomOrg);
    expect(loomOrg.name).toBe("Loomcraft Goods");
    expect(loomOrg.url).toBe("https://loomcraft.commerceos.local/");
    expect(loomOrg).not.toHaveProperty("telephone");
    expect(serialized).not.toContain("kitroom");
    expect(serialized).not.toContain("Kitroom");
  });

  it("G22: produces sequential 1-based canonical BreadcrumbList and suppresses single-item trails", () => {
    const crumbs = buildBreadcrumbJsonLd({
      trustedOrigin: "https://kitroom.commerceos.local",
      items: [
        { name: "Home", path: "/" },
        { name: "Collections", path: "/collections" },
        { name: "Field Essentials", path: "/collections/field-essentials?utm_source=x" },
      ],
    });
    expect(crumbs).toEqual({
      "@context": "https://schema.org",
      "@type": "BreadcrumbList",
      itemListElement: [
        {
          "@type": "ListItem",
          position: 1,
          name: "Home",
          item: "https://kitroom.commerceos.local/",
        },
        {
          "@type": "ListItem",
          position: 2,
          name: "Collections",
          item: "https://kitroom.commerceos.local/collections",
        },
        {
          "@type": "ListItem",
          position: 3,
          name: "Field Essentials",
          item: "https://kitroom.commerceos.local/collections/field-essentials",
        },
      ],
    });

    expect(
      buildBreadcrumbJsonLd({
        trustedOrigin: "https://kitroom.commerceos.local",
        items: [{ name: "Home", path: "/" }],
      }),
    ).toBeNull();
  });

  it("G23/G24/G25/G27/G28: formats INR paise exactly, handles single vs multi-variant offers, omits unsupported fields", () => {
    expect(formatMinorUnitsDecimal(0)).toBe("0.00");
    expect(formatMinorUnitsDecimal(5)).toBe("0.05");
    expect(formatMinorUnitsDecimal(329900)).toBe("3299.00");
    expect(formatMinorUnitsDecimal(359950)).toBe("3599.50");
    expect(() => formatMinorUnitsDecimal(-100)).toThrow();
    expect(() => formatMinorUnitsDecimal(12.5)).toThrow();

    // Multi-variant: no top-level sku, AggregateOffer with exact low/high & per-variant availability
    const multi = buildProductJsonLd({
      trustedOrigin: "https://kitroom.commerceos.local",
      product: makeProduct(),
      brandName: "Kitroom Apparel",
    });
    expect(multi["@type"]).toBe("Product");
    expect(multi).not.toHaveProperty("sku");
    expect(multi).not.toHaveProperty("aggregateRating");
    expect(multi).not.toHaveProperty("review");
    expect(multi).not.toHaveProperty("gtin");
    expect(multi).not.toHaveProperty("mpn");
    expect(multi.image).toEqual([
      `https://kitroom.commerceos.local/api/v1/storefront/media/${MEDIA_UUID_1}`,
    ]);
    expect(multi.offers).toMatchObject({
      "@type": "AggregateOffer",
      priceCurrency: "INR",
      lowPrice: "3299.00",
      highPrice: "3599.50",
      offerCount: 2,
      availability: "https://schema.org/InStock",
    });
    const nestedOffers = (multi.offers as { offers: Array<Record<string, unknown>> }).offers;
    expect(nestedOffers[0]).toMatchObject({
      sku: "KR-MTSJ-M",
      price: "3299.00",
      availability: "https://schema.org/InStock",
    });
    expect(nestedOffers[1]).toMatchObject({
      sku: "KR-MTSJ-XL",
      price: "3599.50",
      availability: "https://schema.org/OutOfStock",
    });

    // Single-variant out-of-stock product emits top-level sku + single OutOfStock Offer
    const base = makeProduct();
    const single = buildProductJsonLd({
      trustedOrigin: "https://kitroom.commerceos.local",
      product: makeProduct({
        variants: [{ ...base.variants[0]!, inStock: false }],
        anyVariantInStock: false,
      }),
      brandName: "",
    });
    expect(single.sku).toBe("KR-MTSJ-M");
    expect(single).not.toHaveProperty("brand");
    expect(single.offers).toEqual({
      "@type": "Offer",
      url: "https://kitroom.commerceos.local/products/meridian-track-shell-jacket",
      sku: "KR-MTSJ-M",
      priceCurrency: "INR",
      price: "3299.00",
      availability: "https://schema.org/OutOfStock",
    });
  });

  it("G26: includes mandatory required add-on fees, ignores optional add-ons, and fails closed on invalid mandatory currency", () => {
    const optionalAddon: PublicProductAddon = {
      addonId: "add-opt",
      code: "back-print",
      label: "Optional Name Print",
      type: "TEXT",
      currency: "INR",
      pricePaise: 25000,
      constraints: { required: false },
    };
    const mandatoryAddon: PublicProductAddon = {
      addonId: "add-req",
      code: "base-kit-prep",
      label: "Mandatory Team Crest",
      type: "TEXT",
      currency: "INR",
      pricePaise: 15000,
      constraints: { required: true },
    };

    expect(computeMandatoryAddonFeeMinor([optionalAddon, mandatoryAddon])).toBe(15000);
    expect(computeMandatoryAddonFeeMinor([{ ...mandatoryAddon, currency: "USD" }])).toBeNull();

    const priced = buildProductJsonLd({
      trustedOrigin: "https://kitroom.commerceos.local",
      product: makeProduct({ addons: [optionalAddon, mandatoryAddon] }),
      brandName: "Kitroom Apparel",
    });
    expect(priced.offers).toMatchObject({
      "@type": "AggregateOffer",
      lowPrice: "3449.00", // 3299.00 + 150.00 mandatory; optional 250.00 excluded
      highPrice: "3749.50", // 3599.50 + 150.00 mandatory; optional 250.00 excluded
    });

    const invalidCurrency = buildProductJsonLd({
      trustedOrigin: "https://kitroom.commerceos.local",
      product: makeProduct({ addons: [{ ...mandatoryAddon, currency: "EUR" }] }),
      brandName: "Kitroom Apparel",
    });
    expect(invalidCurrency).not.toHaveProperty("offers");
  });

  it("G30/G31/G32: emits Open Graph and Twitter card metadata with safe public image fallbacks", async () => {
    mockHeaders.mockResolvedValue(new Headers({ host: "kitroom.commerceos.local" }));
    mockBootstrap.mockResolvedValue({
      status: "PUBLISHED",
      host: "kitroom.commerceos.local",
      port: null,
      config: KITROOM_CONFIG,
    });

    mockFetchProduct.mockResolvedValueOnce({
      status: "OK",
      product: makeProduct(),
    });
    const pdpMeta = await generateProductDetailMetadata({
      params: Promise.resolve({ slug: "meridian-track-shell-jacket" }),
      searchParams: Promise.resolve({ sku: "KR-MTSJ-M" }),
    });
    expect(pdpMeta.openGraph).toMatchObject({
      type: "website",
      siteName: "Kitroom Apparel",
      locale: "en_IN",
      url: "https://kitroom.commerceos.local/products/meridian-track-shell-jacket",
      images: [
        {
          url: `https://kitroom.commerceos.local/api/v1/storefront/media/${MEDIA_UUID_1}`,
          alt: "Meridian jacket front view",
          width: 640,
          height: 800,
          type: "image/jpeg",
        },
      ],
    });
    expect(pdpMeta.twitter).toMatchObject({
      card: "summary_large_image",
      images: [`https://kitroom.commerceos.local/api/v1/storefront/media/${MEDIA_UUID_1}`],
    });

    // Collection with public product image
    mockFetchCollectionDetail.mockResolvedValueOnce({
      status: "OK",
      collection: {
        id: "col-1",
        slug: "field-essentials",
        href: "/collections/field-essentials",
        title: "Field Essentials",
        description: "Core matchday layers.",
      },
      products: [
        {
          id: "p-1",
          slug: "aero-training-knit-top",
          href: "/products/aero-training-knit-top",
          title: "Aero Training Knit Top",
          description: null,
          primaryImage: {
            mediaId: MEDIA_UUID_2,
            src: `/api/v1/storefront/media/${MEDIA_UUID_2}`,
            alt: "Aero knit top",
            width: 640,
            height: 800,
            contentType: "image/png",
          },
          price: null,
          categoryTitles: [],
          codAllowed: true,
        },
      ],
      nextCursor: null,
      hasMore: false,
    });
    const colWithImg = await generateCollectionDetailMetadata({
      params: Promise.resolve({ slug: "field-essentials" }),
    });
    expect(colWithImg.twitter).toMatchObject({
      card: "summary_large_image",
      images: [`https://kitroom.commerceos.local/api/v1/storefront/media/${MEDIA_UUID_2}`],
    });

    // Collection with no products/images falls back cleanly to summary card (zero fabricated image)
    mockFetchCollectionDetail.mockResolvedValueOnce({
      status: "OK",
      collection: {
        id: "col-2",
        slug: "empty-collection",
        href: "/collections/empty-collection",
        title: "Empty Collection",
        description: "Coming soon.",
      },
      products: [],
      nextCursor: null,
      hasMore: false,
    });
    const colNoImg = await generateCollectionDetailMetadata({
      params: Promise.resolve({ slug: "empty-collection" }),
    });
    expect(colNoImg.twitter).toEqual({
      card: "summary",
      title: "Empty Collection | Kitroom Apparel",
      description: "Coming soon.",
    });
    expect(colNoImg.openGraph).not.toHaveProperty("images");
  });

  it("G33/G34/G35: escapes script-breakout XSS, renders nonced JSON-LD without dangerouslySetInnerHTML, and blocks signed/private URLs", () => {
    const evilTitle = 'Pro</script><script>alert("xss")</script><!-- & \u2028\u2029 "quoted"';
    const expectedNormalizedTitle = 'Pro</script><script>alert("xss")</script><!-- & "quoted"';

    // Verify low-level serializer escapes U+2028/U+2029 even when callers bypass sanitizeSeoText
    const rawSerialized = serializeSafeJsonLd({ name: evilTitle });
    expect(rawSerialized).toContain("\\u2028\\u2029");
    expect(rawSerialized).not.toContain("\u2028");
    expect(rawSerialized).not.toContain("\u2029");
    expect((JSON.parse(rawSerialized) as { name: string }).name).toBe(evilTitle);

    const payload = buildProductJsonLd({
      trustedOrigin: "https://kitroom.commerceos.local",
      product: makeProduct({ title: evilTitle }),
      brandName: "Kitroom Apparel",
    });

    const serialized = serializeSafeJsonLd(payload);
    expect(serialized).not.toContain("</script>");
    expect(serialized).not.toContain("<script>");
    expect(serialized).not.toContain("<!--");
    expect(serialized).not.toContain("\u2028");
    expect(serialized).not.toContain("\u2029");
    expect(serialized).toContain("\\u003c/script\\u003e");
    const parsed = JSON.parse(serialized) as { name: string };
    expect(parsed.name).toBe(expectedNormalizedTitle);

    const nonce = "AbCdEfGhIjKlMnOpQrStUv==";
    expect(extractRequestCspNonce(new Headers({ "x-nonce": nonce }))).toBe(nonce);
    expect(
      extractRequestCspNonce(new Headers({ "x-nonce": "bad;script-src 'unsafe-inline'" })),
    ).toBeUndefined();

    const html = renderToStaticMarkup(React.createElement(JsonLdScript, { data: payload, nonce }));
    expect(html).toContain(`nonce="${nonce}"`);
    expect(html).toContain('type="application/ld+json"');
    expect(html).not.toContain("</script><script>");
    const match = html.match(/<script[^>]*>([\s\S]*?)<\/script>/);
    expect(match?.[1]).toBeTruthy();
    expect((JSON.parse(match![1]!) as { name: string }).name).toBe(expectedNormalizedTitle);

    // G35: Signed S3/MinIO URLs, private downloads, data URIs & external hosts are stripped
    const badImages: StorefrontMediaModel[] = [
      {
        mediaId: "bad-1",
        src: "https://s3.amazonaws.com/commerceos-media/secret.jpg?X-Amz-Signature=deadbeef",
        alt: "Presigned leak",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
      },
      {
        mediaId: "bad-2",
        src: "/api/v1/account/returns/123/evidence/456/download",
        alt: "Private return evidence",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
      },
      {
        mediaId: "bad-3",
        src: "data:image/svg+xml,<svg onload=alert(1)>",
        alt: "Data URI",
        width: 100,
        height: 100,
        contentType: null,
      },
      {
        mediaId: "bad-4",
        src: "https://evil.example/tracker.png",
        alt: "External host",
        width: 640,
        height: 800,
        contentType: "image/png",
      },
    ];
    for (const bad of badImages) {
      expect(
        resolveSafePublicMediaImage("https://kitroom.commerceos.local", bad, "Alt"),
      ).toBeNull();
    }

    const strippedProduct = buildProductJsonLd({
      trustedOrigin: "https://kitroom.commerceos.local",
      product: makeProduct({
        images: badImages.map((img, i) => ({ ...img, variantId: null, sortOrder: i })),
      }),
      brandName: "Kitroom Apparel",
    });
    expect(strippedProduct).not.toHaveProperty("image");
  });
});
