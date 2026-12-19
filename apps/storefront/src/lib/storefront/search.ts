import type { PublicSearchSuggestion } from "@commerceos/api-client";
import { formatMinorCurrency } from "@commerceos/ui";
import { EMPTY_CATALOG_STATE, MAX_CATALOG_QUERY_LENGTH } from "./catalog-state";
import { buildCatalogHref } from "./catalog-url";
import type { StorefrontMediaModel } from "./content-types";
import { adaptStorefrontMedia } from "./media";
import { normalizeContentSlug } from "./presentation";

export const MIN_SUGGESTION_QUERY_LENGTH = 2;
export const MAX_SUGGESTION_QUERY_LENGTH = 80;
export const MAX_SEARCH_QUERY_LENGTH = MAX_CATALOG_QUERY_LENGTH;
export const DEFAULT_SUGGESTION_LIMIT = 8;
export const SEARCH_DEBOUNCE_MS = 280;

export interface StorefrontSearchSuggestionModel {
  readonly productId: string;
  readonly slug: string;
  readonly title: string;
  readonly matchedSku: string | null;
  readonly suggestionType: "PRODUCT" | "SKU";
  readonly formattedPrice: string | null;
  readonly thumbnail: StorefrontMediaModel | null;
  /**
   * Navigates to catalog search for the matched product title until `/products/[slug]` ships in Phase 8D.
   */
  readonly targetHref: string;
}

export type SearchSubmissionValidation =
  | { readonly kind: "empty" }
  | { readonly kind: "invalid"; readonly message: string }
  | { readonly kind: "valid"; readonly query: string };

/**
 * Strips prohibited control and bidirectional override characters and normalizes NFC
 * while preserving spaces during interactive typing.
 */
export function sanitizeSearchInputText(raw: string): string {
  const nfc = raw.normalize("NFC");
  let out = "";
  for (let i = 0; i < nfc.length; i++) {
    const code = nfc.charCodeAt(i);
    if (
      (code >= 0x00 && code <= 0x1f) ||
      (code >= 0x7f && code <= 0x9f) ||
      (code >= 0x202a && code <= 0x202e) ||
      (code >= 0x2066 && code <= 0x2069)
    ) {
      continue;
    }
    out += nfc[i];
  }
  return out;
}

export function validateSearchSubmission(raw: string): SearchSubmissionValidation {
  const cleaned = sanitizeSearchInputText(raw).trim();
  if (cleaned.length === 0) {
    return { kind: "empty" };
  }
  if (cleaned.length > MAX_SEARCH_QUERY_LENGTH) {
    return {
      kind: "invalid",
      message: `Search query must not exceed ${MAX_SEARCH_QUERY_LENGTH} characters.`,
    };
  }
  return { kind: "valid", query: cleaned };
}

export function normalizeSuggestionQuery(raw: string): string | null {
  const cleaned = sanitizeSearchInputText(raw).trim();
  if (
    cleaned.length < MIN_SUGGESTION_QUERY_LENGTH ||
    cleaned.length > MAX_SUGGESTION_QUERY_LENGTH
  ) {
    return null;
  }
  return cleaned;
}

export function buildGlobalSearchHref(query: string): string {
  const cleaned = sanitizeSearchInputText(query).trim();
  if (!cleaned) {
    return "/products";
  }
  return buildCatalogHref("/products", {
    ...EMPTY_CATALOG_STATE,
    q: cleaned.slice(0, MAX_SEARCH_QUERY_LENGTH),
    sort: "RELEVANCE",
  });
}

export function adaptSearchSuggestion(
  dto: PublicSearchSuggestion | null | undefined,
): StorefrontSearchSuggestionModel | null {
  if (!dto) {
    return null;
  }
  const productId = typeof dto.productId === "string" ? dto.productId.trim() : "";
  const slug = normalizeContentSlug(dto.slug);
  const title = typeof dto.title === "string" ? sanitizeSearchInputText(dto.title).trim() : "";

  if (!productId || !slug || !title) {
    return null;
  }

  const matchedSku =
    typeof dto.matchedSku === "string"
      ? sanitizeSearchInputText(dto.matchedSku).trim() || null
      : null;

  const suggestionType = dto.suggestionType === "SKU" ? "SKU" : "PRODUCT";

  const formattedPrice =
    typeof dto.minPricePaise === "number" &&
    Number.isSafeInteger(dto.minPricePaise) &&
    dto.minPricePaise >= 0 &&
    (dto.currency === undefined || dto.currency === "INR")
      ? formatMinorCurrency(dto.minPricePaise, "INR")
      : null;

  const thumbnail = adaptStorefrontMedia(dto.primaryImage, title);

  return {
    productId,
    slug,
    title,
    matchedSku,
    suggestionType,
    formattedPrice,
    thumbnail,
    targetHref: buildGlobalSearchHref(title),
  };
}

export function adaptSearchSuggestions(
  items: readonly PublicSearchSuggestion[] | null | undefined,
  maxItems: number = DEFAULT_SUGGESTION_LIMIT,
): readonly StorefrontSearchSuggestionModel[] {
  if (!Array.isArray(items) || items.length === 0) {
    return [];
  }
  const boundedMax = Math.min(Math.max(maxItems, 1), DEFAULT_SUGGESTION_LIMIT);
  const adapted: StorefrontSearchSuggestionModel[] = [];
  const seenIds = new Set<string>();

  for (const item of items) {
    const model = adaptSearchSuggestion(item);
    if (!model || seenIds.has(model.productId)) {
      continue;
    }
    seenIds.add(model.productId);
    adapted.push(model);
    if (adapted.length >= boundedMax) {
      break;
    }
  }

  return adapted;
}
