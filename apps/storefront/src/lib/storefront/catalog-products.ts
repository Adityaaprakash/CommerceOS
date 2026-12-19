import {
  buildStorefrontProductsQuery,
  type PublicProductPage,
  type StorefrontProductSearchParams,
} from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";
import { assertServerRuntime } from "../config/env.server";
import {
  DEFAULT_CATALOG_PAGE_SIZE,
  MAX_CATALOG_PAGE_SIZE,
  type CatalogDiscoveryState,
} from "./catalog-state";
import { classifyStorefrontReadError } from "./content-errors";
import type { StorefrontProductCardModel } from "./content-types";
import { adaptProductCard } from "./presentation";
import { signedStorefrontGet, type StorefrontReadContext } from "./request-helper";

assertServerRuntime("apps/storefront/src/lib/storefront/catalog-products");

const PRODUCTS_PATH = "/api/v1/storefront/products";

export type CatalogProductsLoadResult =
  | {
      readonly status: "OK";
      readonly products: readonly StorefrontProductCardModel[];
      readonly nextCursor: string | null;
      readonly hasMore: boolean;
    }
  | {
      readonly status: "INVALID_QUERY";
      readonly reason: "INVALID_CURSOR" | "INVALID_FILTERS";
      readonly message: string;
    }
  | { readonly status: "UNAVAILABLE" }
  | {
      readonly status: "RATE_LIMITED";
      readonly retryAfterSeconds?: number;
      readonly message: string;
    }
  | {
      readonly status: "ERROR";
      readonly httpStatus: number;
      readonly message: string;
    };

/**
 * Translates validated storefront discovery state into backend API query parameters,
 * never forwarding arbitrary raw browser URL query strings.
 */
export function toBackendProductsQuery(
  state: CatalogDiscoveryState,
  limitOverride?: number,
): StorefrontProductSearchParams {
  const effectiveLimit =
    typeof limitOverride === "number" && Number.isInteger(limitOverride)
      ? Math.min(Math.max(limitOverride, 1), MAX_CATALOG_PAGE_SIZE)
      : state.limit !== null
        ? Math.min(Math.max(state.limit, 1), MAX_CATALOG_PAGE_SIZE)
        : DEFAULT_CATALOG_PAGE_SIZE;

  const attrTokens = [...state.attrs]
    .filter((a) => a.values.length > 0)
    .sort((a, b) => a.code.localeCompare(b.code))
    .map((a) => `${a.code}:${[...a.values].sort((x, y) => x.localeCompare(y)).join(",")}`);

  const sortMode = state.sort === "RELEVANCE" && !state.q ? "NEWEST" : state.sort;

  return {
    ...(state.q ? { q: state.q } : {}),
    ...(state.category ? { category: state.category } : {}),
    ...(state.collection ? { collection: state.collection } : {}),
    ...(attrTokens.length > 0 ? { attr: attrTokens } : {}),
    ...(state.minPricePaise !== null ? { minPrice: state.minPricePaise } : {}),
    ...(state.maxPricePaise !== null ? { maxPrice: state.maxPricePaise } : {}),
    sort: sortMode,
    ...(state.cursor ? { cursor: state.cursor } : {}),
    limit: effectiveLimit,
  };
}

export async function fetchCatalogProducts(
  context: StorefrontReadContext,
  state: CatalogDiscoveryState,
  options: { readonly limit?: number } = {},
): Promise<CatalogProductsLoadResult> {
  assertServerRuntime("fetchCatalogProducts");

  const apiParams = toBackendProductsQuery(state, options.limit);
  const queryString = buildStorefrontProductsQuery(apiParams);

  try {
    const res = await signedStorefrontGet<PublicProductPage>(context, PRODUCTS_PATH, queryString);
    if (!res.ok) {
      return res.reason === "UNRESOLVED_HOST"
        ? { status: "UNAVAILABLE" }
        : { status: "ERROR", httpStatus: 503, message: "Storefront configuration unavailable." };
    }

    const data = res.response.data;
    if (!data || !Array.isArray(data.items)) {
      return {
        status: "ERROR",
        httpStatus: 502,
        message: "Received an unexpected catalog payload.",
      };
    }

    const products: StorefrontProductCardModel[] = [];
    for (const raw of data.items) {
      const adapted = adaptProductCard(raw);
      if (adapted) {
        products.push(adapted);
      }
    }

    return {
      status: "OK",
      products,
      nextCursor: typeof data.nextCursor === "string" ? data.nextCursor : null,
      hasMore: Boolean(data.hasMore && data.nextCursor),
    };
  } catch (error) {
    if (error instanceof StorefrontApiError) {
      if (error.category === "RATE_LIMITED") {
        return {
          status: "RATE_LIMITED",
          retryAfterSeconds: error.retryAfterSeconds,
          message: "Too many catalog requests right now. Please wait a moment and try again.",
        };
      }
      if (error.status === 400 || error.status === 422) {
        const isCursorIssue =
          Boolean(state.cursor) &&
          (error.status === 400 ||
            error.violations.some((v) => v.pointer.toLowerCase().includes("cursor")) ||
            /cursor/i.test(error.detail));
        return {
          status: "INVALID_QUERY",
          reason: isCursorIssue ? "INVALID_CURSOR" : "INVALID_FILTERS",
          message: isCursorIssue
            ? "This catalog page link has expired or no longer matches the active filters."
            : error.detail || "One or more catalog filters are invalid for this storefront.",
        };
      }
    }

    const classified = classifyStorefrontReadError(error);
    if (classified.kind === "UNAVAILABLE") {
      return { status: "UNAVAILABLE" };
    }
    return {
      status: "ERROR",
      httpStatus: classified.httpStatus,
      message: "Catalog service is temporarily unavailable.",
    };
  }
}
