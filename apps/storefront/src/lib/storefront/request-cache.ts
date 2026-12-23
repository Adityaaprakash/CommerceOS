import { cache } from "react";
import { headers } from "next/headers";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { assertServerRuntime, loadServerStorefrontEnv } from "../config/env.server";
import { resolveStorefrontBootstrap, type StorefrontBootstrapResult } from "../tenant/bootstrap";
import { fetchPublishedCollectionDetail } from "./collections";
import { fetchPublishedStorefrontPage } from "./content";
import type {
  StorefrontCollectionDetailLoadResult,
  StorefrontPageLoadResult,
} from "./content-types";
import { fetchStorefrontContentPage, type StorefrontContentPageLoadResult } from "./pages";
import { fetchPublishedProductDetail } from "./product-detail";
import type { StorefrontProductDetailLoadResult } from "./product-detail-types";

assertServerRuntime("apps/storefront/src/lib/storefront/request-cache");

/**
 * Per-request React `cache()` memoization strictly scoped to a single Next.js Server Component
 * render pass (deduplicating `generateMetadata()` and `Page()` backend calls for the SAME
 * incoming HTTP request). Zero cross-request or cross-tenant state is ever retained.
 */
export const getCachedStorefrontBootstrap = cache(async (): Promise<StorefrontBootstrapResult> => {
  assertServerRuntime("getCachedStorefrontBootstrap");
  const requestHeaders = await headers();
  const env = loadServerStorefrontEnv();
  return resolveStorefrontBootstrap({ headers: requestHeaders, env });
});

export const getCachedPublishedStorefrontPage = cache(
  async (rawSlug: string): Promise<StorefrontPageLoadResult> => {
    assertServerRuntime("getCachedPublishedStorefrontPage");
    const requestHeaders = await headers();
    const env = loadServerStorefrontEnv();
    return fetchPublishedStorefrontPage({ headers: requestHeaders, env }, rawSlug);
  },
);

export const getCachedStorefrontContentPage = cache(
  async (
    rawSlug: string,
    config: StorefrontConfigResponse,
  ): Promise<StorefrontContentPageLoadResult> => {
    assertServerRuntime("getCachedStorefrontContentPage");
    const requestHeaders = await headers();
    const env = loadServerStorefrontEnv();
    return fetchStorefrontContentPage({ headers: requestHeaders, env }, rawSlug, config);
  },
);

export const getCachedPublishedProductDetail = cache(
  async (rawSlug: string): Promise<StorefrontProductDetailLoadResult> => {
    assertServerRuntime("getCachedPublishedProductDetail");
    const requestHeaders = await headers();
    const env = loadServerStorefrontEnv();
    return fetchPublishedProductDetail({ headers: requestHeaders, env }, rawSlug);
  },
);

export const getCachedPublishedCollectionDetail = cache(
  async (
    rawSlug: string,
    limit: number,
    cursor = "",
  ): Promise<StorefrontCollectionDetailLoadResult> => {
    assertServerRuntime("getCachedPublishedCollectionDetail");
    const requestHeaders = await headers();
    const env = loadServerStorefrontEnv();
    return fetchPublishedCollectionDetail({ headers: requestHeaders, env }, rawSlug, {
      limit,
      cursor: cursor.length > 0 ? cursor : null,
    });
  },
);
