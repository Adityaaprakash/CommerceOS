import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { assertServerRuntime } from "../config/env.server";
import { fetchPublishedStorefrontPage } from "./content";
import {
  adaptContentPageModel,
  DISALLOWED_DIRECT_PAGE_SLUGS,
  type StorefrontContentPageModel,
} from "./page-presentation";
import { normalizeContentSlug } from "./presentation";
import type { StorefrontReadContext } from "./request-helper";

assertServerRuntime("apps/storefront/src/lib/storefront/pages");

export type StorefrontContentPageLoadResult =
  | { readonly status: "OK"; readonly page: StorefrontContentPageModel }
  | { readonly status: "NOT_FOUND" }
  | { readonly status: "UNAVAILABLE" }
  | { readonly status: "ERROR"; readonly httpStatus: number };

/**
 * Fetches and adapts a published storefront informational/policy page cleanly.
 * Rejects reserved homepage slugs (`home`) and unknown/malformed slugs with `NOT_FOUND`.
 */
export async function fetchStorefrontContentPage(
  context: StorefrontReadContext,
  rawSlug: string,
  config: StorefrontConfigResponse,
): Promise<StorefrontContentPageLoadResult> {
  assertServerRuntime("fetchStorefrontContentPage");

  const safeSlug = normalizeContentSlug(rawSlug);
  if (!safeSlug || DISALLOWED_DIRECT_PAGE_SLUGS.has(safeSlug)) {
    return { status: "NOT_FOUND" };
  }

  const res = await fetchPublishedStorefrontPage(context, safeSlug);
  if (res.status === "UNAVAILABLE") {
    return { status: "UNAVAILABLE" };
  }
  if (res.status === "NOT_FOUND") {
    return { status: "NOT_FOUND" };
  }
  if (res.status === "ERROR") {
    return { status: "ERROR", httpStatus: res.httpStatus };
  }

  const adapted = adaptContentPageModel(res.page, config);
  if (!adapted) {
    return { status: "NOT_FOUND" };
  }

  return { status: "OK", page: adapted };
}
