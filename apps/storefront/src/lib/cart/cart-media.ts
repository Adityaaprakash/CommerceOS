import type { PublicProductDetail } from "@commerceos/api-client";
import { normalizeContentSlug } from "../storefront/presentation";
import { adaptStorefrontMedia } from "../storefront/media";
import type { CartItemModel } from "./cart-contract";

export interface CartItemMedia {
  readonly src: string;
  readonly alt: string;
  readonly variantLabel?: string | null;
}

export type CartItemMediaMap = Readonly<Record<string, CartItemMedia>>;

const RAW_INTERNAL_SIG_RE =
  /(?:^|[;|])\s*(?:attr|val)\s*=|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i;

export function isRawInternalOptionSignature(raw: string | null | undefined): boolean {
  if (typeof raw !== "string") {
    return false;
  }
  return RAW_INTERNAL_SIG_RE.test(raw.trim());
}

/**
 * Formats authoritative human-readable variant option labels (e.g. `"Color: Slate · Size: M"`)
 * from an already-fetched `PublicProductDetail` without extra network calls.
 */
export function resolveVariantDisplayLabelFromDetail(
  detail: PublicProductDetail,
  variantId: string,
): string | null {
  const matched = (detail.variants ?? []).find((v) => v.id === variantId);
  if (!matched || !Array.isArray(matched.options) || matched.options.length === 0) {
    return null;
  }
  const parts = matched.options
    .map((opt) => {
      const label = opt.attributeLabel?.trim() || "";
      const value = opt.valueLabel?.trim() || "";
      if (label && value) {
        return `${label}: ${value}`;
      }
      return value || label || null;
    })
    .filter((part): part is string => Boolean(part));
  return parts.length > 0 ? parts.join(" · ") : null;
}

/**
 * Returns a shopper-safe variant display string, preferring authoritative option labels and
 * suppressing raw internal UUID/attribute signatures (`attr=<UUID>;val=<UUID>`) or `"default"`.
 */
export function formatShopperVariantLabel(
  optionSignature?: string | null,
  resolvedLabel?: string | null,
): string | null {
  const cleanResolved = resolvedLabel?.trim();
  if (cleanResolved && !isRawInternalOptionSignature(cleanResolved)) {
    return cleanResolved;
  }
  const cleanSig = optionSignature?.trim();
  if (!cleanSig || cleanSig.toLowerCase() === "default" || isRawInternalOptionSignature(cleanSig)) {
    return null;
  }
  return cleanSig;
}

export function resolveMediaFromPublicProductDetail(
  detail: PublicProductDetail,
  variantId: string,
): CartItemMedia | null {
  const images = detail.images ?? [];
  const variantMatch = images.find((img) => img.variantId === variantId && img.mediaId);
  const chosen = variantMatch ?? images.find((img) => img.mediaId);
  const fallbackAlt = detail.title?.trim() || "Product image";
  const adapted = adaptStorefrontMedia(chosen, fallbackAlt);
  const variantLabel = resolveVariantDisplayLabelFromDetail(detail, variantId);
  if (!adapted) {
    return null;
  }
  return {
    src: adapted.src,
    alt: adapted.alt,
    ...(variantLabel ? { variantLabel } : {}),
  };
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
