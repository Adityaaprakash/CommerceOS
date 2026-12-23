import type { PublicProductAddon, StorefrontConfigResponse } from "@commerceos/api-client";
import { assertServerRuntime } from "../config/env.server";
import { resolveStorefrontBrandName } from "../navigation/storefront-navigation";
import type { StorefrontMediaModel } from "../storefront/content-types";
import { extractSafeBffMediaPath } from "../storefront/media";
import type { ProductDetailModel, ProductVariantModel } from "../storefront/product-detail-types";
import { buildCanonicalUrl } from "./canonical";
import { extractPlainTextFromRichText, sanitizeSeoText } from "./metadata";

assertServerRuntime("apps/storefront/src/lib/seo/structured-data");

export interface ValidatedPublicSocialImage {
  readonly url: string;
  readonly alt: string;
  readonly width?: number;
  readonly height?: number;
  readonly type?: "image/jpeg" | "image/png";
}

export interface BreadcrumbTrailItem {
  readonly name: string;
  readonly path: string;
}

/**
 * Converts a non-negative integer minor-unit amount (INR paise) into an exact two-decimal
 * Schema.org / Google Merchant Center monetary string without floating-point arithmetic.
 */
export function formatMinorUnitsDecimal(amountMinor: number): string {
  if (typeof amountMinor !== "number" || !Number.isSafeInteger(amountMinor) || amountMinor < 0) {
    throw new Error("Monetary amount must be a non-negative safe integer in minor units.");
  }
  const major = Math.trunc(amountMinor / 100);
  const minor = amountMinor % 100;
  return `${major}.${String(minor).padStart(2, "0")}`;
}

/**
 * Serializes a JSON-LD object into an XSS-safe JSON string suitable for inline `<script type="application/ld+json">`.
 * Escapes `<`, `>`, `&`, U+2028, and U+2029 as standard RFC 8259 `\uXXXX` sequences so merchant or catalog text
 * containing `</script>`, `<!--`, quotes, or HTML markup can never break out of the script element while parsing
 * back losslessly via `JSON.parse`.
 */
export function serializeSafeJsonLd(payload: Readonly<Record<string, unknown>>): string {
  const rawJson = JSON.stringify(payload);
  if (typeof rawJson !== "string") {
    throw new Error("Failed to serialize JSON-LD payload.");
  }
  return rawJson
    .replace(/</g, "\\u003c")
    .replace(/>/g, "\\u003e")
    .replace(/&/g, "\\u0026")
    .replace(/\u2028/g, "\\u2028")
    .replace(/\u2029/g, "\\u2029");
}

/**
 * Validates that a media model points strictly to the tenant-scoped public BFF media endpoint
 * (`/api/v1/storefront/media/{uuid}`), rejecting private signed S3/MinIO URLs, evidence downloads,
 * invoice links, data URIs, or arbitrary third-party hosts.
 */
export function resolveSafePublicMediaImage(
  trustedOrigin: string,
  media: StorefrontMediaModel | null | undefined,
  fallbackAlt: string,
): ValidatedPublicSocialImage | null {
  if (!media) {
    return null;
  }
  const safeBffPath = extractSafeBffMediaPath(media.src);
  if (!safeBffPath) {
    return null;
  }
  const url = buildCanonicalUrl(trustedOrigin, safeBffPath);
  const alt =
    sanitizeSeoText(media.alt, 180) ?? sanitizeSeoText(fallbackAlt, 180) ?? "Product image";
  return {
    url,
    alt,
    ...(typeof media.width === "number" && media.width > 0 ? { width: media.width } : {}),
    ...(typeof media.height === "number" && media.height > 0 ? { height: media.height } : {}),
    ...(media.contentType ? { type: media.contentType } : {}),
  };
}

const PUBLIC_EMAIL_RE = /^[^\s@<>]+@[^\s@<>]+\.[^\s@<>]+$/;
const PUBLIC_PHONE_RE = /^\+?[0-9][0-9\s()-]{5,24}$/;

export function buildOrganizationJsonLd(options: {
  readonly trustedOrigin: string;
  readonly config: StorefrontConfigResponse;
}): Record<string, unknown> {
  const brandName = resolveStorefrontBrandName(options.config);
  const homeUrl = buildCanonicalUrl(options.trustedOrigin, "/");
  const legalName = sanitizeSeoText(options.config.merchant?.legalName, 160);
  const rawEmail = options.config.merchant?.supportEmail?.trim() ?? "";
  const rawPhone = options.config.merchant?.supportPhone?.trim() ?? "";

  const email = rawEmail && PUBLIC_EMAIL_RE.test(rawEmail) ? rawEmail : null;
  const telephone = rawPhone && PUBLIC_PHONE_RE.test(rawPhone) ? rawPhone : null;

  return {
    "@context": "https://schema.org",
    "@type": "Organization",
    "@id": `${homeUrl}#organization`,
    name: brandName,
    url: homeUrl,
    ...(legalName ? { legalName } : {}),
    ...(email ? { email } : {}),
    ...(telephone ? { telephone } : {}),
  };
}

export function buildWebSiteJsonLd(options: {
  readonly trustedOrigin: string;
  readonly config: StorefrontConfigResponse;
}): Record<string, unknown> {
  const brandName = resolveStorefrontBrandName(options.config);
  const homeUrl = buildCanonicalUrl(options.trustedOrigin, "/");
  const searchBaseUrl = buildCanonicalUrl(options.trustedOrigin, "/products");
  const tagline = sanitizeSeoText(options.config.theme?.settings?.footer?.tagline, 200);

  return {
    "@context": "https://schema.org",
    "@type": "WebSite",
    "@id": `${homeUrl}#website`,
    name: brandName,
    url: homeUrl,
    ...(tagline ? { description: tagline } : {}),
    publisher: {
      "@id": `${homeUrl}#organization`,
    },
    potentialAction: {
      "@type": "SearchAction",
      target: {
        "@type": "EntryPoint",
        urlTemplate: `${searchBaseUrl}?q={search_term_string}`,
      },
      "query-input": "required name=search_term_string",
    },
  };
}

export function buildBreadcrumbJsonLd(options: {
  readonly trustedOrigin: string;
  readonly items: readonly BreadcrumbTrailItem[];
}): Record<string, unknown> | null {
  const validItems: { name: string; item: string }[] = [];
  for (const entry of options.items) {
    const cleanName = sanitizeSeoText(entry.name, 160);
    if (!cleanName) continue;
    validItems.push({
      name: cleanName,
      item: buildCanonicalUrl(options.trustedOrigin, entry.path),
    });
  }
  if (validItems.length < 2) {
    return null;
  }

  return {
    "@context": "https://schema.org",
    "@type": "BreadcrumbList",
    itemListElement: validItems.map((entry, idx) => ({
      "@type": "ListItem",
      position: idx + 1,
      name: entry.name,
      item: entry.item,
    })),
  };
}

/**
 * Computes the mandatory per-unit customization fee in paise from required product add-ons.
 * Returns `null` if any required add-on has a non-INR currency or invalid minor-unit price so
 * structured offers fail closed rather than misrepresenting mandatory charges.
 */
export function computeMandatoryAddonFeeMinor(
  addons: readonly PublicProductAddon[],
): number | null {
  let mandatoryTotal = 0;
  for (const addon of addons) {
    if (!addon?.constraints?.required) {
      continue;
    }
    const currency = addon.currency ?? "INR";
    const fee = addon.pricePaise ?? 0;
    if (currency !== "INR" || typeof fee !== "number" || !Number.isSafeInteger(fee) || fee < 0) {
      return null;
    }
    mandatoryTotal += fee;
  }
  return mandatoryTotal;
}

function buildVariantOfferName(productTitle: string, variant: ProductVariantModel): string {
  if (!variant.options || variant.options.length === 0) {
    return productTitle;
  }
  const summary = variant.options
    .map((opt) => `${opt.attributeLabel}: ${opt.valueLabel}`)
    .join(", ");
  return sanitizeSeoText(`${productTitle} (${summary})`, 200) ?? productTitle;
}

export function buildProductJsonLd(options: {
  readonly trustedOrigin: string;
  readonly product: ProductDetailModel;
  readonly brandName: string;
}): Record<string, unknown> {
  const { trustedOrigin, product, brandName } = options;
  const canonicalUrl = buildCanonicalUrl(trustedOrigin, `/products/${product.slug}`);
  const cleanTitle = sanitizeSeoText(product.title, 160) ?? product.slug;
  const richDescription = extractPlainTextFromRichText(product.descriptionDocument, 500);
  const cleanDescription =
    richDescription ??
    sanitizeSeoText(product.description, 500) ??
    `${cleanTitle} from ${brandName}.`;

  const imageUrls: string[] = [];
  const seenUrls = new Set<string>();
  for (const img of product.images) {
    const validated = resolveSafePublicMediaImage(trustedOrigin, img, cleanTitle);
    if (validated && !seenUrls.has(validated.url)) {
      seenUrls.add(validated.url);
      imageUrls.push(validated.url);
    }
  }

  const mandatoryAddonMinor = computeMandatoryAddonFeeMinor(product.addons);
  const validInrVariants = product.variants.filter(
    (v) =>
      v.price.currency === "INR" &&
      typeof v.price.amountMinor === "number" &&
      Number.isSafeInteger(v.price.amountMinor) &&
      v.price.amountMinor >= 0 &&
      typeof v.sku === "string" &&
      v.sku.trim().length > 0,
  );

  let offersNode: Record<string, unknown> | null = null;
  let singleVariantSku: string | null = null;

  if (mandatoryAddonMinor !== null && validInrVariants.length === 1) {
    const only = validInrVariants[0]!;
    singleVariantSku = only.sku.trim();
    const effectivePriceMinor = only.price.amountMinor + mandatoryAddonMinor;
    offersNode = {
      "@type": "Offer",
      url: canonicalUrl,
      sku: singleVariantSku,
      priceCurrency: "INR",
      price: formatMinorUnitsDecimal(effectivePriceMinor),
      availability: only.inStock ? "https://schema.org/InStock" : "https://schema.org/OutOfStock",
    };
  } else if (mandatoryAddonMinor !== null && validInrVariants.length > 1) {
    const effectivePrices = validInrVariants.map((v) => v.price.amountMinor + mandatoryAddonMinor);
    const lowMinor = Math.min(...effectivePrices);
    const highMinor = Math.max(...effectivePrices);
    const anyInStock = validInrVariants.some((v) => v.inStock);

    offersNode = {
      "@type": "AggregateOffer",
      url: canonicalUrl,
      priceCurrency: "INR",
      lowPrice: formatMinorUnitsDecimal(lowMinor),
      highPrice: formatMinorUnitsDecimal(highMinor),
      offerCount: validInrVariants.length,
      availability: anyInStock ? "https://schema.org/InStock" : "https://schema.org/OutOfStock",
      offers: validInrVariants.map((variant) => ({
        "@type": "Offer",
        name: buildVariantOfferName(cleanTitle, variant),
        sku: variant.sku.trim(),
        url: `${canonicalUrl}?sku=${encodeURIComponent(variant.sku.trim())}`,
        priceCurrency: "INR",
        price: formatMinorUnitsDecimal(variant.price.amountMinor + mandatoryAddonMinor),
        availability: variant.inStock
          ? "https://schema.org/InStock"
          : "https://schema.org/OutOfStock",
      })),
    };
  }

  const cleanBrandName = sanitizeSeoText(brandName, 120);

  return {
    "@context": "https://schema.org",
    "@type": "Product",
    "@id": `${canonicalUrl}#product`,
    name: cleanTitle,
    description: cleanDescription,
    url: canonicalUrl,
    ...(imageUrls.length > 0 ? { image: imageUrls } : {}),
    ...(singleVariantSku ? { sku: singleVariantSku } : {}),
    ...(cleanBrandName
      ? {
          brand: {
            "@type": "Brand",
            name: cleanBrandName,
          },
        }
      : {}),
    ...(offersNode ? { offers: offersNode } : {}),
  };
}
