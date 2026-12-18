import type { PublicCollectionDetail, PublicCollectionPage } from "@commerceos/api-client";
import { assertServerRuntime } from "../config/env.server";
import { classifyStorefrontReadError } from "./content-errors";
import type {
  StorefrontCollectionCardModel,
  StorefrontCollectionDetailLoadResult,
  StorefrontCollectionIndexLoadResult,
  StorefrontProductCardModel,
} from "./content-types";
import { adaptCollectionCard, adaptProductCard, normalizeContentSlug } from "./presentation";
import { signedStorefrontGet, type StorefrontReadContext } from "./request-helper";

assertServerRuntime("apps/storefront/src/lib/storefront/collections");

const COLLECTIONS_PATH = "/api/v1/storefront/collections";
const DEFAULT_COLLECTIONS_LIMIT = 20;
const MAX_COLLECTIONS_LIMIT = 24;

export interface FetchCollectionsOptions {
  readonly cursor?: string | null;
  readonly limit?: number;
}

function sanitizeCursor(raw: string | null | undefined): string | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (trimmed.length === 0 || trimmed.length > 512) {
    return null;
  }
  for (let i = 0; i < trimmed.length; i++) {
    const code = trimmed.charCodeAt(i);
    if (code <= 0x20 || code === 0x7f) {
      return null;
    }
  }
  return trimmed;
}

function normalizePageLimit(raw: number | undefined): number {
  if (typeof raw !== "number" || !Number.isInteger(raw)) {
    return DEFAULT_COLLECTIONS_LIMIT;
  }
  return Math.min(Math.max(raw, 1), MAX_COLLECTIONS_LIMIT);
}

export async function fetchPublishedCollections(
  context: StorefrontReadContext,
  options: FetchCollectionsOptions = {},
): Promise<StorefrontCollectionIndexLoadResult> {
  assertServerRuntime("fetchPublishedCollections");

  const qs = new URLSearchParams();
  qs.set("limit", String(normalizePageLimit(options.limit)));
  const safeCursor = sanitizeCursor(options.cursor);
  if (safeCursor) {
    qs.set("cursor", safeCursor);
  }

  try {
    const res = await signedStorefrontGet<PublicCollectionPage>(
      context,
      COLLECTIONS_PATH,
      qs.toString(),
    );
    if (!res.ok) {
      return res.reason === "UNRESOLVED_HOST"
        ? { status: "UNAVAILABLE" }
        : { status: "ERROR", httpStatus: 503 };
    }

    const data = res.response.data;
    if (!data || !Array.isArray(data.items)) {
      return { status: "ERROR", httpStatus: 502 };
    }

    const collections: StorefrontCollectionCardModel[] = [];
    for (const raw of data.items) {
      const adapted = adaptCollectionCard(raw);
      if (adapted) {
        collections.push(adapted);
      }
    }

    return {
      status: "OK",
      collections,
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

export async function fetchPublishedCollectionDetail(
  context: StorefrontReadContext,
  rawSlug: string,
  options: FetchCollectionsOptions = {},
): Promise<StorefrontCollectionDetailLoadResult> {
  assertServerRuntime("fetchPublishedCollectionDetail");

  const slug = normalizeContentSlug(rawSlug);
  if (!slug) {
    return { status: "NOT_FOUND" };
  }

  const uriPath = `${COLLECTIONS_PATH}/${encodeURIComponent(slug)}`;
  const qs = new URLSearchParams();
  qs.set("limit", String(normalizePageLimit(options.limit)));
  const safeCursor = sanitizeCursor(options.cursor);
  if (safeCursor) {
    qs.set("cursor", safeCursor);
  }

  try {
    const res = await signedStorefrontGet<PublicCollectionDetail>(context, uriPath, qs.toString());
    if (!res.ok) {
      return res.reason === "UNRESOLVED_HOST"
        ? { status: "UNAVAILABLE" }
        : { status: "ERROR", httpStatus: 503 };
    }

    const data = res.response.data;
    const adaptedCollection = adaptCollectionCard(data);
    if (!adaptedCollection) {
      return { status: "ERROR", httpStatus: 502 };
    }

    const products: StorefrontProductCardModel[] = [];
    if (Array.isArray(data.products)) {
      for (const rawProduct of data.products) {
        const adapted = adaptProductCard(rawProduct);
        if (adapted) {
          products.push(adapted);
        }
      }
    }

    return {
      status: "OK",
      collection: adaptedCollection,
      products,
      nextCursor: typeof data.nextCursor === "string" ? data.nextCursor : null,
      hasMore: Boolean(data.hasMore && data.nextCursor),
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
