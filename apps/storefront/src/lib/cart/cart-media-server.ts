import type { PublicProductDetail } from "@commerceos/api-client";
import { assertServerRuntime } from "../config/env.server";
import { normalizeContentSlug } from "../storefront/presentation";
import { signedStorefrontGet, type StorefrontReadContext } from "../storefront/request-helper";
import type { CartItemModel } from "./cart-contract";
import {
  resolveMediaFromPublicProductDetail,
  type CartItemMedia,
  type CartItemMediaMap,
} from "./cart-media";

assertServerRuntime("apps/storefront/src/lib/cart/cart-media-server");

/**
 * Resolves verified product thumbnails for SSR cart rendering via the existing signed
 * `/api/v1/storefront/products/{slug}` endpoint with graceful fallback for unpublished items.
 */
export async function resolveSsrCartItemMediaMap(
  context: StorefrontReadContext,
  items: readonly CartItemModel[],
): Promise<CartItemMediaMap> {
  assertServerRuntime("resolveSsrCartItemMediaMap");
  if (items.length === 0) {
    return {};
  }

  const uniqueSlugs = Array.from(
    new Set(
      items
        .map((item) => normalizeContentSlug(item.productSlug))
        .filter((slug): slug is string => Boolean(slug)),
    ),
  );
  if (uniqueSlugs.length === 0) {
    return {};
  }

  const bySlug = new Map<string, PublicProductDetail | null>();
  await Promise.all(
    uniqueSlugs.map(async (slug) => {
      try {
        const res = await signedStorefrontGet<PublicProductDetail>(
          context,
          `/api/v1/storefront/products/${slug}`,
        );
        bySlug.set(slug, res.ok ? res.response.data : null);
      } catch {
        bySlug.set(slug, null);
      }
    }),
  );

  const out: Record<string, CartItemMedia> = {};
  for (const item of items) {
    const slug = normalizeContentSlug(item.productSlug);
    if (!slug) {
      continue;
    }
    const detail = bySlug.get(slug);
    if (!detail) {
      continue;
    }
    const resolved = resolveMediaFromPublicProductDetail(detail, item.variantId);
    if (resolved) {
      out[item.itemId] = resolved;
    }
  }
  return out;
}
