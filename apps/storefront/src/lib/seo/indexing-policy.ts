export type StorefrontQueryParamsInput =
  | URLSearchParams
  | Readonly<Record<string, string | readonly string[] | undefined>>
  | undefined;

export interface RouteRobotsDirective {
  readonly index: boolean;
  readonly follow: boolean;
  readonly headerValue: "noindex, nofollow" | "noindex, follow" | null;
  readonly emitCanonical: boolean;
}

const VALID_SLUG_SEGMENT_RE = /^[a-z0-9]+(?:-[a-z0-9]+)*$/;

const PRIVATE_OR_SYSTEM_PREFIXES = [
  "/account",
  "/auth",
  "/cart",
  "/checkout",
  "/preview",
  "/track",
  "/dev",
  "/api",
] as const;

/**
 * Known external campaign/analytics attribution parameters that do not alter storefront content
 * and must be stripped from canonical URLs without forcing public base pages into `noindex`.
 */
const HARMLESS_TRACKING_PARAM_KEYS = new Set([
  "utm_source",
  "utm_medium",
  "utm_campaign",
  "utm_term",
  "utm_content",
  "utm_id",
  "fbclid",
  "gclid",
  "dclid",
  "msclkid",
  "ttclid",
  "twclid",
  "igshid",
  "mc_cid",
  "mc_eid",
  "ref",
  "_hsenc",
  "_hsmi",
  "srsltid",
]);

/**
 * Client-side variant preselection parameters on `/products/[slug]` that select an initial
 * variant option on the same published product resource and resolve to the base PDP canonical.
 */
const PDP_UI_PRESELECTION_KEYS = new Set(["sku", "variant"]);

export function isHarmlessTrackingParam(rawKey: string): boolean {
  const lower = rawKey.trim().toLowerCase();
  return lower.startsWith("utm_") || HARMLESS_TRACKING_PARAM_KEYS.has(lower);
}

export function isPrivateOrSystemPath(pathname: string): boolean {
  const clean = pathname.trim().toLowerCase();
  for (const prefix of PRIVATE_OR_SYSTEM_PREFIXES) {
    if (clean === prefix || clean.startsWith(`${prefix}/`)) {
      return true;
    }
  }
  return false;
}

export type MatchedPublicRouteKind =
  | "HOME"
  | "PRODUCTS_INDEX"
  | "PRODUCT_DETAIL"
  | "COLLECTIONS_INDEX"
  | "COLLECTION_DETAIL"
  | "CONTENT_PAGE";

export function matchPublicRouteShape(pathname: string): MatchedPublicRouteKind | null {
  if (pathname === "/") {
    return "HOME";
  }
  const normalized =
    pathname.endsWith("/") && pathname.length > 1 ? pathname.slice(0, -1) : pathname;
  if (normalized === "/products") {
    return "PRODUCTS_INDEX";
  }
  if (normalized === "/collections") {
    return "COLLECTIONS_INDEX";
  }

  const segments = normalized.split("/").filter((s) => s.length > 0);
  if (segments.length === 2) {
    const [head, rawSlug] = segments as [string, string];
    let decodedSlug: string;
    try {
      decodedSlug = decodeURIComponent(rawSlug).trim().toLowerCase();
    } catch {
      return null;
    }
    if (
      decodedSlug.length < 2 ||
      decodedSlug.length > 160 ||
      !VALID_SLUG_SEGMENT_RE.test(decodedSlug)
    ) {
      return null;
    }
    if (head === "products") {
      return "PRODUCT_DETAIL";
    }
    if (head === "collections") {
      return "COLLECTION_DETAIL";
    }
    if (head === "pages" && decodedSlug !== "home") {
      return "CONTENT_PAGE";
    }
  }

  return null;
}

function listQueryKeys(query: StorefrontQueryParamsInput): string[] {
  if (!query) {
    return [];
  }
  if (query instanceof URLSearchParams) {
    return Array.from(new Set(Array.from(query.keys())));
  }
  const keys: string[] = [];
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined) continue;
    if (Array.isArray(value) && value.length === 0) continue;
    keys.push(key);
  }
  return keys;
}

/**
 * Determines whether query parameters represent a non-canonical discovery/search/filter/cursor
 * variation (which must emit `noindex, follow` and omit `rel="canonical"` to avoid duplicate
 * facet crawl traps, leaked HMAC cursors, or conflicting canonical+noindex signals).
 */
export function hasNonCanonicalQueryVariation(
  routeKind: MatchedPublicRouteKind,
  query: StorefrontQueryParamsInput,
): boolean {
  const keys = listQueryKeys(query);
  for (const key of keys) {
    if (isHarmlessTrackingParam(key)) {
      continue;
    }
    if (routeKind === "PRODUCT_DETAIL" && PDP_UI_PRESELECTION_KEYS.has(key.trim().toLowerCase())) {
      continue;
    }
    return true;
  }
  return false;
}

export function resolvePublicIndexingAllowedFromEnv(
  source: Readonly<Record<string, string | undefined>> = process.env,
): boolean {
  const nodeEnv = source.NODE_ENV?.trim() || "development";
  const rawDeploy = source.STOREFRONT_DEPLOYMENT_ENV?.trim().toLowerCase();
  const isPreview =
    rawDeploy === "preview" ||
    (!rawDeploy && source.VERCEL_ENV?.trim().toLowerCase() === "preview");
  if (isPreview) {
    return false;
  }
  const explicit = source.STOREFRONT_PUBLIC_INDEXING?.trim().toLowerCase();
  if (explicit === "true") {
    return true;
  }
  if (explicit === "false") {
    return false;
  }
  const effectiveDeploy = rawDeploy || nodeEnv;
  return nodeEnv === "production" && effectiveDeploy === "production";
}

export function resolvePublicRouteIndexingPolicy(options: {
  readonly routeKind: MatchedPublicRouteKind;
  readonly query?: StorefrontQueryParamsInput;
  readonly allowPublicIndexing: boolean;
}): RouteRobotsDirective {
  const hasVariation = hasNonCanonicalQueryVariation(options.routeKind, options.query);

  if (!options.allowPublicIndexing) {
    return {
      index: false,
      follow: false,
      headerValue: "noindex, nofollow",
      emitCanonical: !hasVariation,
    };
  }

  if (hasVariation) {
    return {
      index: false,
      follow: true,
      headerValue: "noindex, follow",
      emitCanonical: false,
    };
  }

  return {
    index: true,
    follow: true,
    headerValue: null,
    emitCanonical: true,
  };
}

/**
 * Computes the HTTP `X-Robots-Tag` value to attach in `src/proxy.ts` for HTML/RSC page requests.
 * Private, auth, account, cart, checkout, tracking, dev, and unknown routes always receive
 * `noindex, nofollow`. Clean public routes omit `X-Robots-Tag` only when public indexing is active.
 */
export function resolveMiddlewareRobotsTag(options: {
  readonly pathname: string;
  readonly searchParams?: URLSearchParams;
  readonly allowPublicIndexing: boolean;
}): "noindex, nofollow" | "noindex, follow" | null {
  if (!options.allowPublicIndexing || isPrivateOrSystemPath(options.pathname)) {
    return "noindex, nofollow";
  }

  const routeKind = matchPublicRouteShape(options.pathname);
  if (!routeKind) {
    return "noindex, nofollow";
  }

  return resolvePublicRouteIndexingPolicy({
    routeKind,
    query: options.searchParams,
    allowPublicIndexing: options.allowPublicIndexing,
  }).headerValue;
}
