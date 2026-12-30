import type {
  PublicCollectionPage,
  PublicProductPage,
  StorefrontConfigResponse,
} from "@commerceos/api-client";
import { assertServerRuntime, type ServerStorefrontEnv } from "../config/env.server";
import { fetchPublishedStorefrontPage } from "../storefront/content";
import { DISALLOWED_DIRECT_PAGE_SLUGS } from "../storefront/page-presentation";
import { normalizeContentSlug } from "../storefront/presentation";
import { signedStorefrontGet, type StorefrontReadContext } from "../storefront/request-helper";
import { buildCanonicalUrl } from "./canonical";

assertServerRuntime("apps/storefront/src/lib/seo/sitemap");

export const MAX_URLS_PER_SITEMAP = 45_000;
const PRODUCTS_PAGE_LIMIT = 24;
const COLLECTIONS_PAGE_LIMIT = 24;
const MAX_PAGINATION_PAGES = 2_500;
const CONTENT_PAGE_FETCH_CONCURRENCY = 4;

export interface SitemapUrlEntry {
  readonly loc: string;
  readonly lastmod: string | null;
}

export type SitemapEnumerationResult =
  | {
      readonly ok: true;
      readonly entries: readonly SitemapUrlEntry[];
    }
  | {
      readonly ok: false;
      readonly status: "UNAVAILABLE" | "UPSTREAM_ERROR";
    };

/**
 * Validates an authoritative backend timestamp (`publishedAt`) as an ISO-8601 `lastmod` value.
 * Never fabricates timestamps or falls back to the current request clock.
 */
export function normalizeIsoLastmod(raw: string | null | undefined): string | null {
  if (typeof raw !== "string" || raw.trim().length === 0) {
    return null;
  }
  const parsedMs = Date.parse(raw.trim());
  if (!Number.isFinite(parsedMs)) {
    return null;
  }
  const date = new Date(parsedMs);
  const year = date.getUTCFullYear();
  if (year < 2000 || year > 2100) {
    return null;
  }
  return date.toISOString();
}

function pickLatestIsoTimestamp(timestamps: readonly (string | null | undefined)[]): string | null {
  let latestMs: number | null = null;
  let latestIso: string | null = null;
  for (const raw of timestamps) {
    const normalized = normalizeIsoLastmod(raw);
    if (!normalized) continue;
    const ms = Date.parse(normalized);
    if (latestMs === null || ms > latestMs) {
      latestMs = ms;
      latestIso = normalized;
    }
  }
  return latestIso;
}

export function escapeXml(value: string): string {
  return value
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&apos;");
}

async function enumerateAllPublishedCollections(
  context: StorefrontReadContext,
): Promise<
  | { readonly ok: true; readonly items: readonly { slug: string; lastmod: string | null }[] }
  | { readonly ok: false; readonly status: "UNAVAILABLE" | "UPSTREAM_ERROR" }
> {
  const collected: { slug: string; lastmod: string | null }[] = [];
  const seenSlugs = new Set<string>();
  const seenCursors = new Set<string>();
  let cursor: string | null = null;

  for (let pageIndex = 0; pageIndex < MAX_PAGINATION_PAGES; pageIndex += 1) {
    const qs = new URLSearchParams({ limit: String(COLLECTIONS_PAGE_LIMIT) });
    if (cursor) {
      qs.set("cursor", cursor);
    }

    try {
      const res = await signedStorefrontGet<PublicCollectionPage>(
        context,
        "/api/v1/storefront/collections",
        qs.toString(),
      );
      if (!res.ok) {
        return {
          ok: false,
          status: res.reason === "UNRESOLVED_HOST" ? "UNAVAILABLE" : "UPSTREAM_ERROR",
        };
      }
      const data = res.response.data;
      if (!data || !Array.isArray(data.items)) {
        return { ok: false, status: "UPSTREAM_ERROR" };
      }

      for (const item of data.items) {
        const safeSlug = normalizeContentSlug(item?.slug);
        if (!safeSlug || seenSlugs.has(safeSlug)) {
          continue;
        }
        seenSlugs.add(safeSlug);
        collected.push({
          slug: safeSlug,
          lastmod: normalizeIsoLastmod(item?.publishedAt),
        });
      }

      const nextCursor =
        typeof data.nextCursor === "string" && data.nextCursor.trim().length > 0
          ? data.nextCursor.trim()
          : null;
      if (!data.hasMore || !nextCursor) {
        return { ok: true, items: collected };
      }
      if (seenCursors.has(nextCursor)) {
        // Guard against any pathological cursor cycle.
        return { ok: true, items: collected };
      }
      seenCursors.add(nextCursor);
      cursor = nextCursor;
    } catch {
      return { ok: false, status: "UPSTREAM_ERROR" };
    }
  }

  return { ok: true, items: collected };
}

async function enumerateAllPublishedProducts(
  context: StorefrontReadContext,
): Promise<
  | { readonly ok: true; readonly items: readonly { slug: string; lastmod: string | null }[] }
  | { readonly ok: false; readonly status: "UNAVAILABLE" | "UPSTREAM_ERROR" }
> {
  const collected: { slug: string; lastmod: string | null }[] = [];
  const seenSlugs = new Set<string>();
  const seenCursors = new Set<string>();
  let cursor: string | null = null;

  for (let pageIndex = 0; pageIndex < MAX_PAGINATION_PAGES; pageIndex += 1) {
    const qs = new URLSearchParams({
      limit: String(PRODUCTS_PAGE_LIMIT),
      sort: "NEWEST",
    });
    if (cursor) {
      qs.set("cursor", cursor);
    }

    try {
      const res = await signedStorefrontGet<PublicProductPage>(
        context,
        "/api/v1/storefront/products",
        qs.toString(),
      );
      if (!res.ok) {
        return {
          ok: false,
          status: res.reason === "UNRESOLVED_HOST" ? "UNAVAILABLE" : "UPSTREAM_ERROR",
        };
      }
      const data = res.response.data;
      if (!data || !Array.isArray(data.items)) {
        return { ok: false, status: "UPSTREAM_ERROR" };
      }

      for (const item of data.items) {
        const safeSlug = normalizeContentSlug(item?.slug);
        if (!safeSlug || seenSlugs.has(safeSlug)) {
          continue;
        }
        seenSlugs.add(safeSlug);
        collected.push({
          slug: safeSlug,
          lastmod: normalizeIsoLastmod(item?.publishedAt),
        });
      }

      const nextCursor =
        typeof data.nextCursor === "string" && data.nextCursor.trim().length > 0
          ? data.nextCursor.trim()
          : null;
      if (!data.hasMore || !nextCursor) {
        return { ok: true, items: collected };
      }
      if (seenCursors.has(nextCursor)) {
        return { ok: true, items: collected };
      }
      seenCursors.add(nextCursor);
      cursor = nextCursor;
    } catch {
      return { ok: false, status: "UPSTREAM_ERROR" };
    }
  }

  return { ok: true, items: collected };
}

async function enumeratePublishedPages(
  context: StorefrontReadContext,
  config: StorefrontConfigResponse,
): Promise<
  | {
      readonly ok: true;
      readonly homeLastmod: string | null;
      readonly pages: readonly { slug: string; lastmod: string | null }[];
    }
  | { readonly ok: false; readonly status: "UNAVAILABLE" | "UPSTREAM_ERROR" }
> {
  const rawSlugs = Array.isArray(config.publishedPageSlugs) ? config.publishedPageSlugs : [];
  const hasHomePage = rawSlugs.some((s) => normalizeContentSlug(s) === "home");

  let homeLastmod: string | null = normalizeIsoLastmod(config.theme?.publishedAt);
  if (hasHomePage) {
    const homeRes = await fetchPublishedStorefrontPage(context, "home");
    if (homeRes.status === "UNAVAILABLE") {
      return { ok: false, status: "UNAVAILABLE" };
    }
    if (homeRes.status === "ERROR") {
      return { ok: false, status: "UPSTREAM_ERROR" };
    }
    if (homeRes.status === "OK") {
      homeLastmod = pickLatestIsoTimestamp([homeLastmod, homeRes.page.publishedAt]);
    }
  }

  const candidateSlugs: string[] = [];
  const seen = new Set<string>();
  for (const raw of rawSlugs) {
    const safe = normalizeContentSlug(raw);
    if (!safe || DISALLOWED_DIRECT_PAGE_SLUGS.has(safe) || seen.has(safe)) {
      continue;
    }
    seen.add(safe);
    candidateSlugs.push(safe);
  }

  const verifiedPages: { slug: string; lastmod: string | null }[] = [];
  for (let i = 0; i < candidateSlugs.length; i += CONTENT_PAGE_FETCH_CONCURRENCY) {
    const batch = candidateSlugs.slice(i, i + CONTENT_PAGE_FETCH_CONCURRENCY);
    const results = await Promise.all(
      batch.map(async (slug) => ({
        slug,
        res: await fetchPublishedStorefrontPage(context, slug),
      })),
    );
    for (const { slug, res } of results) {
      if (res.status === "UNAVAILABLE") {
        return { ok: false, status: "UNAVAILABLE" };
      }
      if (res.status === "ERROR") {
        return { ok: false, status: "UPSTREAM_ERROR" };
      }
      if (res.status === "OK") {
        verifiedPages.push({
          slug,
          lastmod: normalizeIsoLastmod(res.page.publishedAt),
        });
      }
    }
  }

  return { ok: true, homeLastmod, pages: verifiedPages };
}

/**
 * Enumerates every published public resource for the verified tenant across all cursor pages.
 * Excludes drafts, archived products, unpublished pages/collections, private/account/auth/cart/checkout/track/dev routes,
 * search queries, and filter variations. Fails closed on upstream errors so truncated sitemaps are never served.
 */
export async function enumerateTenantSitemapEntries(options: {
  readonly trustedOrigin: string;
  readonly config: StorefrontConfigResponse;
  readonly requestHeaders: Headers;
  readonly env: ServerStorefrontEnv;
}): Promise<SitemapEnumerationResult> {
  assertServerRuntime("enumerateTenantSitemapEntries");

  const readContext: StorefrontReadContext = {
    headers: options.requestHeaders,
    env: options.env,
  };

  const [pagesRes, collectionsRes, productsRes] = await Promise.all([
    enumeratePublishedPages(readContext, options.config),
    enumerateAllPublishedCollections(readContext),
    enumerateAllPublishedProducts(readContext),
  ]);

  if (!pagesRes.ok) return pagesRes;
  if (!collectionsRes.ok) return collectionsRes;
  if (!productsRes.ok) return productsRes;

  const latestProductLastmod = pickLatestIsoTimestamp(productsRes.items.map((p) => p.lastmod));
  const latestCollectionLastmod = pickLatestIsoTimestamp(
    collectionsRes.items.map((c) => c.lastmod),
  );
  const homeLastmod = pickLatestIsoTimestamp([
    pagesRes.homeLastmod,
    latestCollectionLastmod,
    latestProductLastmod,
  ]);

  const entries: SitemapUrlEntry[] = [
    {
      loc: buildCanonicalUrl(options.trustedOrigin, "/"),
      lastmod: homeLastmod,
    },
    {
      loc: buildCanonicalUrl(options.trustedOrigin, "/products"),
      lastmod: latestProductLastmod,
    },
    {
      loc: buildCanonicalUrl(options.trustedOrigin, "/collections"),
      lastmod: latestCollectionLastmod,
    },
  ];

  for (const collection of collectionsRes.items) {
    entries.push({
      loc: buildCanonicalUrl(options.trustedOrigin, `/collections/${collection.slug}`),
      lastmod: collection.lastmod,
    });
  }

  for (const product of productsRes.items) {
    entries.push({
      loc: buildCanonicalUrl(options.trustedOrigin, `/products/${product.slug}`),
      lastmod: product.lastmod,
    });
  }

  for (const page of pagesRes.pages) {
    entries.push({
      loc: buildCanonicalUrl(options.trustedOrigin, `/pages/${page.slug}`),
      lastmod: page.lastmod,
    });
  }

  return { ok: true, entries };
}

export function renderSitemapUrlsetXml(entries: readonly SitemapUrlEntry[]): string {
  const lines = [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">',
  ];
  for (const entry of entries) {
    lines.push("  <url>");
    lines.push(`    <loc>${escapeXml(entry.loc)}</loc>`);
    if (entry.lastmod) {
      lines.push(`    <lastmod>${escapeXml(entry.lastmod)}</lastmod>`);
    }
    lines.push("  </url>");
  }
  lines.push("</urlset>");
  return `${lines.join("\n")}\n`;
}

export function renderSitemapIndexXml(
  trustedOrigin: string,
  shardCount: number,
  lastmod: string | null,
): string {
  const baseSitemapUrl = buildCanonicalUrl(trustedOrigin, "/sitemap.xml");
  const lines = [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<sitemapindex xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">',
  ];
  for (let part = 1; part <= shardCount; part += 1) {
    lines.push("  <sitemap>");
    lines.push(`    <loc>${escapeXml(`${baseSitemapUrl}?part=${part}`)}</loc>`);
    if (lastmod) {
      lines.push(`    <lastmod>${escapeXml(lastmod)}</lastmod>`);
    }
    lines.push("  </sitemap>");
  }
  lines.push("</sitemapindex>");
  return `${lines.join("\n")}\n`;
}

export function buildTenantRobotsTxt(options: {
  readonly trustedOrigin: string | null;
  readonly allowPublicIndexing: boolean;
  readonly isPublishedTenant: boolean;
}): string {
  if (!options.isPublishedTenant || !options.allowPublicIndexing || !options.trustedOrigin) {
    return ["User-agent: *", "Disallow: /", ""].join("\n");
  }

  const sitemapUrl = buildCanonicalUrl(options.trustedOrigin, "/sitemap.xml");
  return [
    "User-agent: *",
    "Allow: /",
    "Allow: /api/v1/storefront/media/",
    "Disallow: /api/",
    "Disallow: /account",
    "Disallow: /auth",
    "Disallow: /cart",
    "Disallow: /checkout",
    "Disallow: /preview",
    "Disallow: /track",
    "Disallow: /dev/",
    "",
    `Sitemap: ${sitemapUrl}`,
    "",
  ].join("\n");
}
