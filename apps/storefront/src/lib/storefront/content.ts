import type { StorefrontConfigResponse, StorefrontPageResponse } from "@commerceos/api-client";
import { assertServerRuntime } from "../config/env.server";
import { fetchPublishedCollections } from "./collections";
import { classifyStorefrontReadError } from "./content-errors";
import type {
  StorefrontCollectionCardModel,
  StorefrontHomePageModel,
  StorefrontHomeSectionModel,
  StorefrontPageLoadResult,
  StorefrontProductCardModel,
} from "./content-types";
import {
  adaptPageSections,
  normalizeContentSlug,
  resolveFallbackHeroFromConfig,
} from "./presentation";
import { fetchPublishedProducts } from "./products";
import { signedStorefrontGet, type StorefrontReadContext } from "./request-helper";

assertServerRuntime("apps/storefront/src/lib/storefront/content");

const DEFAULT_HOME_COLLECTIONS_LIMIT = 4;
const DEFAULT_HOME_PRODUCTS_LIMIT = 8;

function isValidPageResponse(data: unknown): data is StorefrontPageResponse {
  if (!data || typeof data !== "object") {
    return false;
  }
  const candidate = data as Partial<StorefrontPageResponse>;
  return typeof candidate.slug === "string" && typeof candidate.title === "string";
}

export async function fetchPublishedStorefrontPage(
  context: StorefrontReadContext,
  rawSlug: string,
): Promise<StorefrontPageLoadResult> {
  assertServerRuntime("fetchPublishedStorefrontPage");

  const slug = normalizeContentSlug(rawSlug);
  if (!slug) {
    return { status: "NOT_FOUND" };
  }

  const uriPath = `/api/v1/storefront/pages/${encodeURIComponent(slug)}`;

  try {
    const res = await signedStorefrontGet<StorefrontPageResponse>(context, uriPath);
    if (!res.ok) {
      return res.reason === "UNRESOLVED_HOST"
        ? { status: "UNAVAILABLE" }
        : { status: "ERROR", httpStatus: 503 };
    }
    if (!isValidPageResponse(res.response.data)) {
      return { status: "ERROR", httpStatus: 502 };
    }
    return { status: "OK", page: res.response.data };
  } catch (error) {
    const classified = classifyStorefrontReadError(error);
    if (classified.kind === "UNAVAILABLE") {
      return { status: "UNAVAILABLE" };
    }
    if (classified.kind === "NOT_FOUND") {
      return { status: "NOT_FOUND" };
    }
    return { status: "ERROR", httpStatus: classified.httpStatus };
  }
}

export type StorefrontHomepageLoadResult =
  | { readonly status: "OK"; readonly model: StorefrontHomePageModel }
  | { readonly status: "UNAVAILABLE" }
  | { readonly status: "ERROR"; readonly httpStatus: number };

/**
 * Fetches homepage sections (`pages/home`), published collections, and published products in parallel
 * per request without cross-request sharing or request waterfalls.
 */
export async function fetchStorefrontHomepage(
  context: StorefrontReadContext,
  config: StorefrontConfigResponse,
): Promise<StorefrontHomepageLoadResult> {
  assertServerRuntime("fetchStorefrontHomepage");

  const [pageResult, collectionsResult, productsResult] = await Promise.all([
    fetchPublishedStorefrontPage(context, "home"),
    fetchPublishedCollections(context, { limit: 12 }),
    fetchPublishedProducts(context, { limit: 12 }),
  ]);

  if (pageResult.status === "UNAVAILABLE") {
    return { status: "UNAVAILABLE" };
  }
  if (pageResult.status === "ERROR") {
    return { status: "ERROR", httpStatus: pageResult.httpStatus };
  }
  if (collectionsResult.status === "UNAVAILABLE" || productsResult.status === "UNAVAILABLE") {
    return { status: "UNAVAILABLE" };
  }
  if (collectionsResult.status === "ERROR") {
    return { status: "ERROR", httpStatus: collectionsResult.httpStatus };
  }
  if (productsResult.status === "ERROR") {
    return { status: "ERROR", httpStatus: productsResult.httpStatus };
  }

  let sections: readonly StorefrontHomeSectionModel[] = [];
  let pageTitle = config.merchant?.displayName?.trim() || "Storefront";
  let seoTitle: string | null = null;
  let seoDescription: string | null = null;

  if (pageResult.status === "OK") {
    sections = adaptPageSections(pageResult.page);
    pageTitle = pageResult.page.title?.trim() || pageTitle;
    seoTitle = pageResult.page.seo?.title?.trim() || null;
    seoDescription = pageResult.page.seo?.description?.trim() || null;
  }

  if (sections.length === 0) {
    sections = [resolveFallbackHeroFromConfig(config)];
  }

  const collectionsSection = sections.find(
    (s): s is Extract<StorefrontHomeSectionModel, { type: "FEATURED_COLLECTIONS" }> =>
      s.type === "FEATURED_COLLECTIONS",
  );
  const productsSection = sections.find(
    (s): s is Extract<StorefrontHomeSectionModel, { type: "NEW_ARRIVALS" }> =>
      s.type === "NEW_ARRIVALS",
  );

  const maxCollections = collectionsSection?.maxItems ?? DEFAULT_HOME_COLLECTIONS_LIMIT;
  const maxProducts = productsSection?.maxItems ?? DEFAULT_HOME_PRODUCTS_LIMIT;

  const featuredCollections: readonly StorefrontCollectionCardModel[] =
    collectionsResult.collections.slice(0, maxCollections);
  const featuredProducts: readonly StorefrontProductCardModel[] = productsResult.products.slice(
    0,
    maxProducts,
  );

  return {
    status: "OK",
    model: {
      pageTitle,
      seoTitle,
      seoDescription,
      sections,
      featuredCollections,
      featuredProducts,
    },
  };
}
