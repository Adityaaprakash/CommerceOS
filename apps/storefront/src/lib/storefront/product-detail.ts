import type { PublicProductDetail } from "@commerceos/api-client";
import { assertServerRuntime } from "../config/env.server";
import { classifyStorefrontReadError } from "./content-errors";
import { normalizeContentSlug } from "./presentation";
import type { StorefrontProductDetailLoadResult } from "./product-detail-types";
import { adaptProductDetail } from "./product-presentation";
import { signedStorefrontGet, type StorefrontReadContext } from "./request-helper";

assertServerRuntime("apps/storefront/src/lib/storefront/product-detail");

const PRODUCTS_BASE_PATH = "/api/v1/storefront/products";

export async function fetchPublishedProductDetail(
  context: StorefrontReadContext,
  rawSlug: string,
): Promise<StorefrontProductDetailLoadResult> {
  assertServerRuntime("fetchPublishedProductDetail");

  const slug = normalizeContentSlug(rawSlug);
  if (!slug) {
    return { status: "NOT_FOUND" };
  }

  try {
    const res = await signedStorefrontGet<PublicProductDetail>(
      context,
      `${PRODUCTS_BASE_PATH}/${encodeURIComponent(slug)}`,
    );
    if (!res.ok) {
      return res.reason === "UNRESOLVED_HOST"
        ? { status: "UNAVAILABLE" }
        : { status: "ERROR", httpStatus: 503 };
    }

    const adapted = adaptProductDetail(res.response.data);
    if (!adapted) {
      return { status: "NOT_FOUND" };
    }

    return {
      status: "OK",
      product: adapted,
    };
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
