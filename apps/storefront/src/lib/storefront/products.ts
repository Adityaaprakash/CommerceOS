import {
  buildStorefrontProductsQuery,
  type PublicProductPage,
  type StorefrontProductSearchParams,
} from "@commerceos/api-client";
import { assertServerRuntime } from "../config/env.server";
import { classifyStorefrontReadError } from "./content-errors";
import type { StorefrontProductCardModel, StorefrontProductListLoadResult } from "./content-types";
import { adaptProductCard } from "./presentation";
import { signedStorefrontGet, type StorefrontReadContext } from "./request-helper";

assertServerRuntime("apps/storefront/src/lib/storefront/products");

const PRODUCTS_PATH = "/api/v1/storefront/products";
const DEFAULT_PRODUCTS_LIMIT = 12;
const MAX_PRODUCTS_LIMIT = 24;

export async function fetchPublishedProducts(
  context: StorefrontReadContext,
  params: Pick<StorefrontProductSearchParams, "collection" | "category" | "cursor" | "limit"> = {},
): Promise<StorefrontProductListLoadResult> {
  assertServerRuntime("fetchPublishedProducts");

  const limit =
    typeof params.limit === "number" && Number.isInteger(params.limit)
      ? Math.min(Math.max(params.limit, 1), MAX_PRODUCTS_LIMIT)
      : DEFAULT_PRODUCTS_LIMIT;

  const queryString = buildStorefrontProductsQuery({
    collection: params.collection,
    category: params.category,
    cursor: params.cursor,
    limit,
  });

  try {
    const res = await signedStorefrontGet<PublicProductPage>(context, PRODUCTS_PATH, queryString);
    if (!res.ok) {
      return res.reason === "UNRESOLVED_HOST"
        ? { status: "UNAVAILABLE" }
        : { status: "ERROR", httpStatus: 503 };
    }

    const data = res.response.data;
    if (!data || !Array.isArray(data.items)) {
      return { status: "ERROR", httpStatus: 502 };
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
    const classified = classifyStorefrontReadError(error);
    if (classified.kind === "UNAVAILABLE") {
      return { status: "UNAVAILABLE" };
    }
    return { status: "ERROR", httpStatus: classified.httpStatus };
  }
}
