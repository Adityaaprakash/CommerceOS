import type { PublicProductDetail } from "@commerceos/api-client";
import { normalizeContentSlug } from "../storefront/presentation";
import { adaptStorefrontMedia } from "../storefront/media";
import type { CartItemModel } from "./cart-contract";

export interface CartItemMedia {
  readonly src: string;
  readonly alt: string;
}

export type CartItemMediaMap = Readonly<Record<string, CartItemMedia>>;

export function resolveMediaFromPublicProductDetail(
  detail: PublicProductDetail,
  variantId: string,
): CartItemMedia | null {
  const images = detail.images ?? [];
  const variantMatch = images.find((img) => img.variantId === variantId && img.mediaId);
  const chosen = variantMatch ?? images.find((img) => img.mediaId);
  const fallbackAlt = detail.title?.trim() || "Product image";
  const adapted = adaptStorefrontMedia(chosen, fallbackAlt);
  if (!adapted) {
    return null;
  }
  return { src: adapted.src, alt: adapted.alt };
}

/**
 * Resolves thumbnail media for cart items on the client using the existing public
 * `/api/v1/storefront/products/{slug}` endpoint without inventing new APIs.
 */
export async function fetchCartItemMediaMapClient(
  items: readonly CartItemModel[],
  cache: Map<string, PublicProductDetail | null>,
  fetchImpl: typeof fetch = fetch,
): Promise<CartItemMediaMap> {
  const slugsToFetch = new Set<string>();
  for (const item of items) {
    const slug = normalizeContentSlug(item.productSlug);
    if (slug && !cache.has(slug)) {
      slugsToFetch.add(slug);
    }
  }

  await Promise.all(
    Array.from(slugsToFetch).map(async (slug) => {
      try {
        const res = await fetchImpl(`/api/v1/storefront/products/${encodeURIComponent(slug)}`, {
          method: "GET",
          credentials: "omit",
          cache: "no-store",
        });
        if (!res.ok) {
          cache.set(slug, null);
          return;
        }
        const detail = (await res.json()) as PublicProductDetail;
        cache.set(slug, detail);
      } catch {
        cache.set(slug, null);
      }
    }),
  );

  const out: Record<string, CartItemMedia> = {};
  for (const item of items) {
    const slug = normalizeContentSlug(item.productSlug);
    if (!slug) {
      continue;
    }
    const detail = cache.get(slug);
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
