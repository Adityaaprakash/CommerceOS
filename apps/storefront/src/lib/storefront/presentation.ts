import { formatMinorCurrency } from "@commerceos/ui";
import type {
  PublicCollectionSummary,
  PublicProductCard,
  StorefrontConfigResponse,
  StorefrontPageResponse,
  StorefrontSectionResponse,
} from "@commerceos/api-client";
import { sanitizeStorefrontHref } from "../navigation/storefront-navigation";
import type {
  ProductPriceSummaryModel,
  StorefrontCollectionCardModel,
  StorefrontHomeSectionModel,
  StorefrontProductCardModel,
} from "./content-types";
import { adaptStorefrontMedia } from "./media";

const VALID_SLUG_RE = /^[a-z0-9]+(?:-[a-z0-9]+)*$/;
const MAX_SECTIONS_PER_PAGE = 12;
const MAX_SECTION_ITEMS = 12;
const MAX_TRUST_ITEMS = 6;
const MARKUP_OR_EVENT_RE =
  /<\s*\/?[a-zA-Z!][^>]*>|\bon[a-z]+\s*=|(javascript|data|vbscript|file)\s*:/i;

function sanitizePlainText(raw: unknown, maxLen: number): string | null {
  if (typeof raw !== "string") {
    return null;
  }
  const normalized = raw.replace(/\s+/g, " ").trim();
  if (normalized.length === 0 || MARKUP_OR_EVENT_RE.test(normalized)) {
    return null;
  }
  return normalized.length > maxLen ? normalized.slice(0, maxLen) : normalized;
}

function normalizeBoundedInt(raw: unknown, min: number, max: number): number | null {
  if (typeof raw !== "number" || !Number.isInteger(raw)) {
    return null;
  }
  if (raw < min || raw > max) {
    return null;
  }
  return raw;
}

/**
 * Validates product/collection/page slugs locally per backend policy before issuing BFF/backend calls.
 */
export function normalizeContentSlug(rawSlug: unknown): string | null {
  if (typeof rawSlug !== "string") {
    return null;
  }
  const trimmed = rawSlug.trim().toLowerCase();
  if (trimmed.length < 2 || trimmed.length > 160) {
    return null;
  }
  if (!VALID_SLUG_RE.test(trimmed)) {
    return null;
  }
  return trimmed;
}

export function adaptStorefrontSection(
  rawSection: StorefrontSectionResponse,
): StorefrontHomeSectionModel | null {
  if (
    !rawSection ||
    typeof rawSection.id !== "string" ||
    rawSection.id.trim().length === 0 ||
    typeof rawSection.position !== "number" ||
    !Number.isInteger(rawSection.position) ||
    rawSection.position < 0 ||
    typeof rawSection.schemaVersion !== "number" ||
    !Number.isInteger(rawSection.schemaVersion) ||
    rawSection.schemaVersion < 1 ||
    !rawSection.props ||
    typeof rawSection.props !== "object"
  ) {
    return null;
  }

  const props = rawSection.props;
  const base = {
    id: rawSection.id,
    position: rawSection.position,
    schemaVersion: rawSection.schemaVersion,
  };

  switch (rawSection.type) {
    case "ANNOUNCEMENT": {
      const text = sanitizePlainText(props.text, 200);
      if (!text) return null;
      const href = props.href != null ? sanitizeStorefrontHref(props.href) : null;
      if (props.href != null && href === null) {
        return { ...base, type: "ANNOUNCEMENT", text, href: null };
      }
      return { ...base, type: "ANNOUNCEMENT", text, href };
    }
    case "HERO": {
      const heading = sanitizePlainText(props.heading, 140);
      if (!heading) return null;
      const subheading = sanitizePlainText(props.subheading, 320);
      const ctaLabel = sanitizePlainText(props.ctaLabel, 48);
      const ctaHref = props.ctaHref != null ? sanitizeStorefrontHref(props.ctaHref) : null;
      return {
        ...base,
        type: "HERO",
        heading,
        subheading,
        ctaLabel: ctaLabel && ctaHref ? ctaLabel : null,
        ctaHref: ctaLabel && ctaHref ? ctaHref : null,
      };
    }
    case "FEATURED_COLLECTIONS": {
      const heading = sanitizePlainText(props.heading, 100);
      const maxItems = normalizeBoundedInt(props.maxItems, 1, MAX_SECTION_ITEMS);
      if (!heading || maxItems === null) return null;
      return { ...base, type: "FEATURED_COLLECTIONS", heading, maxItems };
    }
    case "NEW_ARRIVALS": {
      const heading = sanitizePlainText(props.heading, 100);
      const maxItems = normalizeBoundedInt(props.maxItems, 1, MAX_SECTION_ITEMS);
      if (!heading || maxItems === null) return null;
      return { ...base, type: "NEW_ARRIVALS", heading, maxItems };
    }
    case "TRUST_POLICY_STRIP": {
      if (!Array.isArray(props.items)) return null;
      const items: string[] = [];
      for (const rawItem of props.items) {
        if (items.length >= MAX_TRUST_ITEMS) break;
        const cleaned = sanitizePlainText(rawItem, 80);
        if (cleaned) items.push(cleaned);
      }
      if (items.length === 0) return null;
      return { ...base, type: "TRUST_POLICY_STRIP", items };
    }
    case "FOOTER": {
      const copyright = sanitizePlainText(props.copyright, 160);
      if (!copyright) return null;
      return { ...base, type: "FOOTER", copyright };
    }
    default:
      // Unsupported section types are safely omitted rather than crashing rendering.
      return null;
  }
}

export function adaptPageSections(
  page: StorefrontPageResponse | null | undefined,
): readonly StorefrontHomeSectionModel[] {
  if (!page || !Array.isArray(page.sections)) {
    return [];
  }
  const adapted: StorefrontHomeSectionModel[] = [];
  for (const rawSection of page.sections) {
    const model = adaptStorefrontSection(rawSection);
    if (model) {
      adapted.push(model);
    }
  }
  adapted.sort((a, b) => a.position - b.position);
  return adapted.slice(0, MAX_SECTIONS_PER_PAGE);
}

export function adaptProductPriceSummary(card: PublicProductCard): ProductPriceSummaryModel | null {
  const currency = card.currency ?? "INR";
  if (currency !== "INR") {
    return null;
  }
  const minAmountMinor = card.minPricePaise;
  const maxAmountMinor = card.maxPricePaise ?? card.minPricePaise;
  if (
    typeof minAmountMinor !== "number" ||
    !Number.isSafeInteger(minAmountMinor) ||
    minAmountMinor < 0 ||
    typeof maxAmountMinor !== "number" ||
    !Number.isSafeInteger(maxAmountMinor) ||
    maxAmountMinor < minAmountMinor
  ) {
    return null;
  }

  const isRange = maxAmountMinor > minAmountMinor;
  const formattedMin = formatMinorCurrency(minAmountMinor, "INR");
  const formattedPrice = isRange ? `From ${formattedMin}` : formattedMin;

  const validCompareAt =
    !isRange &&
    typeof card.compareAtPaise === "number" &&
    Number.isSafeInteger(card.compareAtPaise) &&
    card.compareAtPaise > minAmountMinor
      ? card.compareAtPaise
      : null;

  return {
    currency: "INR",
    minAmountMinor,
    maxAmountMinor,
    isRange,
    compareAtMinor: validCompareAt,
    formattedPrice,
    formattedCompareAt: validCompareAt !== null ? formatMinorCurrency(validCompareAt, "INR") : null,
  };
}

export function adaptCollectionCard(
  collection: PublicCollectionSummary | null | undefined,
): StorefrontCollectionCardModel | null {
  if (!collection || typeof collection.id !== "string") {
    return null;
  }
  const slug = normalizeContentSlug(collection.slug);
  const title = sanitizePlainText(collection.title, 140);
  if (!slug || !title) {
    return null;
  }
  return {
    id: collection.id,
    slug,
    href: `/collections/${encodeURIComponent(slug)}`,
    title,
    description: sanitizePlainText(collection.description, 280),
  };
}

export function adaptProductCard(
  product: PublicProductCard | null | undefined,
): StorefrontProductCardModel | null {
  if (!product || typeof product.id !== "string") {
    return null;
  }
  const slug = normalizeContentSlug(product.slug);
  const title = sanitizePlainText(product.title, 160);
  if (!slug || !title) {
    return null;
  }

  const categoryTitles: string[] = [];
  if (Array.isArray(product.categories)) {
    for (const cat of product.categories) {
      const catTitle = sanitizePlainText(cat?.title, 60);
      if (catTitle && categoryTitles.length < 2) {
        categoryTitles.push(catTitle);
      }
    }
  }

  return {
    id: product.id,
    slug,
    href: `/products/${encodeURIComponent(slug)}`,
    title,
    description: sanitizePlainText(product.description, 280),
    primaryImage: adaptStorefrontMedia(product.primaryImage, title),
    price: adaptProductPriceSummary(product),
    categoryTitles,
    codAllowed: Boolean(product.codAllowed),
  };
}

export function resolveFallbackHeroFromConfig(config: StorefrontConfigResponse) {
  const brandName =
    sanitizePlainText(config.theme?.settings?.brandName, 120) ??
    sanitizePlainText(config.merchant?.displayName, 120) ??
    "Storefront";
  const tagline = sanitizePlainText(config.theme?.settings?.footer?.tagline, 240);
  return {
    id: "fallback-hero",
    position: 0,
    schemaVersion: 1,
    type: "HERO" as const,
    heading: brandName,
    subheading: tagline,
    ctaLabel: "Explore Collections",
    ctaHref: "/collections",
  };
}
