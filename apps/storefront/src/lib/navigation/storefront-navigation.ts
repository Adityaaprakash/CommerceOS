import type { StorefrontConfigResponse } from "@commerceos/api-client";

export interface StorefrontNavLink {
  readonly label: string;
  readonly href: string;
}

export interface StorefrontFooterData {
  readonly brandName: string;
  readonly tagline: string | null;
  readonly legalName: string | null;
  readonly supportEmail: string | null;
  readonly supportPhone: string | null;
  readonly grievanceOfficerName: string | null;
  readonly grievanceOfficerContact: string | null;
  readonly navigationLinks: readonly StorefrontNavLink[];
  readonly publishedPages: readonly StorefrontNavLink[];
  readonly copyrightHolder: string;
  readonly showPlatformBadge: boolean;
}

const MAX_NAV_ITEMS = 8;
const MAX_LABEL_LENGTH = 40;
const POLICY_SLUGS = new Set([
  "privacy",
  "privacy-policy",
  "terms",
  "terms-of-service",
  "terms-and-conditions",
  "refunds",
  "refund-policy",
  "returns",
  "returns-and-refunds",
  "shipping",
  "shipping-policy",
  "shipping-and-delivery",
  "cancellation",
  "cancellation-policy",
  "seller",
  "seller-information",
  "grievance",
  "grievance-redressal",
]);

const KNOWN_PAGE_LABELS: Readonly<Record<string, string>> = {
  about: "About",
  contact: "Contact",
  privacy: "Privacy Policy",
  "privacy-policy": "Privacy Policy",
  terms: "Terms & Conditions",
  "terms-of-service": "Terms of Service",
  "terms-and-conditions": "Terms & Conditions",
  refunds: "Returns & Refunds",
  "refund-policy": "Refund Policy",
  returns: "Returns & Refunds",
  "returns-and-refunds": "Returns & Refunds",
  shipping: "Shipping & Delivery",
  "shipping-policy": "Shipping Policy",
  "shipping-and-delivery": "Shipping & Delivery",
  cancellation: "Cancellation Policy",
  "cancellation-policy": "Cancellation Policy",
  seller: "Seller Information",
  "seller-information": "Seller Information",
  grievance: "Grievance Redressal",
  "grievance-redressal": "Grievance Redressal",
};

function hasUnsafeHrefChars(value: string): boolean {
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code <= 0x20 || code === 0x7f || value[i] === "\\") {
      return true;
    }
  }
  return false;
}

/**
 * Validates storefront navigation destinations: permits safe relative paths starting with `/`
 * (excluding `//`, control chars, backslashes, and unsafe URI schemes).
 */
export function sanitizeStorefrontHref(rawHref: unknown): string | null {
  if (typeof rawHref !== "string") {
    return null;
  }
  const trimmed = rawHref.trim();
  if (trimmed.length === 0 || trimmed.length > 240) {
    return null;
  }
  if (hasUnsafeHrefChars(trimmed)) {
    return null;
  }
  if (!trimmed.startsWith("/") || trimmed.startsWith("//") || trimmed.startsWith("/\\")) {
    return null;
  }
  if (/^(javascript|data|vbscript|file):/i.test(trimmed) || trimmed.includes("://")) {
    return null;
  }
  const lower = trimmed.toLowerCase();
  if (
    lower.includes("..") ||
    lower.includes("%2e") ||
    lower.includes("%5c") ||
    lower.startsWith("/api/") ||
    lower === "/api" ||
    lower.startsWith("/actuator")
  ) {
    return null;
  }
  try {
    const decoded = decodeURIComponent(trimmed);
    if (decoded.includes("..") || decoded.includes("\\")) {
      return null;
    }
  } catch {
    return null;
  }
  return trimmed;
}

function cleanText(raw: unknown, maxLen: number): string | null {
  if (typeof raw !== "string") {
    return null;
  }
  const trimmed = raw.replace(/\s+/g, " ").trim();
  if (trimmed.length === 0) {
    return null;
  }
  return trimmed.length > maxLen ? trimmed.slice(0, maxLen) : trimmed;
}

function formatPageSlugLabel(slug: string): string {
  const known = KNOWN_PAGE_LABELS[slug];
  if (known) {
    return known;
  }
  return slug
    .split("-")
    .filter(Boolean)
    .map((part) => part.charAt(0).toUpperCase() + part.slice(1))
    .join(" ");
}

export function resolveStorefrontBrandName(config: StorefrontConfigResponse): string {
  return (
    cleanText(config.theme?.settings?.brandName, 120) ??
    cleanText(config.merchant?.displayName, 120) ??
    "Storefront"
  );
}

/**
 * Builds validated, tenant-specific primary navigation links from published theme configuration.
 * Falls back cleanly to top-level published categories or an empty list without fabricating links.
 */
export function buildStorefrontNavigation(
  config: StorefrontConfigResponse,
): readonly StorefrontNavLink[] {
  const configured = config.theme?.settings?.navigation ?? [];
  const seenHrefs = new Set<string>();
  const items: StorefrontNavLink[] = [];

  for (const item of configured) {
    if (items.length >= MAX_NAV_ITEMS) {
      break;
    }
    const label = cleanText(item.label, MAX_LABEL_LENGTH);
    const href = sanitizeStorefrontHref(item.href);
    if (!label || !href || seenHrefs.has(href)) {
      continue;
    }
    seenHrefs.add(href);
    items.push({ label, href });
  }

  if (items.length > 0) {
    return items;
  }

  for (const category of config.categories ?? []) {
    if (items.length >= 4) {
      break;
    }
    if (category.parentId) {
      continue;
    }
    const label = cleanText(category.title, MAX_LABEL_LENGTH);
    const slug = cleanText(category.slug, 120);
    const href = slug
      ? sanitizeStorefrontHref(`/products?category=${encodeURIComponent(slug)}`)
      : null;
    if (!label || !href || seenHrefs.has(href)) {
      continue;
    }
    seenHrefs.add(href);
    items.push({ label, href });
  }

  return items;
}

/**
 * Builds tenant-specific footer metadata and strictly published page links from backend config.
 * Never fabricates support contacts, legal policies, or compliance claims.
 */
export function buildStorefrontFooterData(config: StorefrontConfigResponse): StorefrontFooterData {
  const brandName = resolveStorefrontBrandName(config);
  const legalName = cleanText(config.merchant?.legalName, 160);
  const tagline = cleanText(config.theme?.settings?.footer?.tagline, 160);
  const showPolicyLinks = config.theme?.settings?.footer?.showPolicyLinks !== false;
  const navigationLinks = buildStorefrontNavigation(config);

  const publishedPages: StorefrontNavLink[] = [];
  const seenPages = new Set<string>();
  for (const rawSlug of config.publishedPageSlugs ?? []) {
    const slug = cleanText(rawSlug, 160)?.toLowerCase();
    if (!slug || !/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(slug)) {
      continue;
    }
    if (!showPolicyLinks && POLICY_SLUGS.has(slug)) {
      continue;
    }
    const href = sanitizeStorefrontHref(`/pages/${slug}`);
    if (!href || seenPages.has(href)) {
      continue;
    }
    seenPages.add(href);
    publishedPages.push({ label: formatPageSlugLabel(slug), href });
  }

  return {
    brandName,
    tagline,
    legalName,
    supportEmail: cleanText(config.merchant?.supportEmail, 160),
    supportPhone: cleanText(config.merchant?.supportPhone, 40),
    grievanceOfficerName: cleanText(config.merchant?.grievanceOfficerName, 120),
    grievanceOfficerContact: cleanText(config.merchant?.grievanceOfficerContact, 160),
    navigationLinks,
    publishedPages,
    copyrightHolder: legalName ?? brandName,
    showPlatformBadge: config.showPlatformBadge !== false,
  };
}
