import type { StorefrontConfigResponse, StorefrontPageResponse } from "@commerceos/api-client";
import { resolveStorefrontBrandName } from "../navigation/storefront-navigation";
import type { StorefrontHomeSectionModel } from "./content-types";
import { adaptPageSections, normalizeContentSlug } from "./presentation";
import { parseSafeRichText, type RichTextDocument } from "./rich-text";

export const DISALLOWED_DIRECT_PAGE_SLUGS = new Set(["home"]);
const DISCLOSURE_RELEVANT_SLUGS = new Set([
  "about",
  "contact",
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

export interface MerchantDisclosureModel {
  readonly slug: string;
  readonly displayName: string;
  readonly legalName: string | null;
  readonly supportEmail: string | null;
  readonly supportPhone: string | null;
  readonly grievanceOfficerName: string | null;
  readonly grievanceOfficerContact: string | null;
}

export interface StorefrontContentPageModel {
  readonly id: string;
  readonly slug: string;
  readonly title: string;
  readonly brandName: string;
  readonly seoTitle: string | null;
  readonly seoDescription: string | null;
  readonly publishedAt: string | null;
  readonly richText: RichTextDocument;
  readonly heroSection: Extract<StorefrontHomeSectionModel, { type: "HERO" }> | null;
  readonly trustItems: readonly string[];
  readonly disclosures: MerchantDisclosureModel;
  readonly showDisclosureSummary: boolean;
}

function sanitizeDisclosureField(raw: unknown, maxLen: number): string | null {
  if (typeof raw !== "string") {
    return null;
  }
  const normalized = raw.replace(/\s+/g, " ").trim();
  if (normalized.length === 0) {
    return null;
  }
  return normalized.length > maxLen ? normalized.slice(0, maxLen) : normalized;
}

export function extractMerchantDisclosures(
  config: StorefrontConfigResponse,
): MerchantDisclosureModel {
  const merchant = config.merchant;
  return {
    slug: sanitizeDisclosureField(merchant?.slug, 120) ?? "storefront",
    displayName: resolveStorefrontBrandName(config),
    legalName: sanitizeDisclosureField(merchant?.legalName, 160),
    supportEmail: sanitizeDisclosureField(merchant?.supportEmail, 320),
    supportPhone: sanitizeDisclosureField(merchant?.supportPhone, 40),
    grievanceOfficerName: sanitizeDisclosureField(merchant?.grievanceOfficerName, 120),
    grievanceOfficerContact: sanitizeDisclosureField(merchant?.grievanceOfficerContact, 320),
  };
}

export function adaptContentPageModel(
  rawPage: StorefrontPageResponse,
  config: StorefrontConfigResponse,
): StorefrontContentPageModel | null {
  const slug = normalizeContentSlug(rawPage.slug);
  const title = sanitizeDisclosureField(rawPage.title, 160);
  if (!slug || DISALLOWED_DIRECT_PAGE_SLUGS.has(slug) || !title) {
    return null;
  }

  const sections = adaptPageSections(rawPage);
  const heroSection =
    sections.find(
      (section): section is Extract<StorefrontHomeSectionModel, { type: "HERO" }> =>
        section.type === "HERO",
    ) ?? null;

  const trustItems: string[] = [];
  for (const section of sections) {
    if (section.type === "TRUST_POLICY_STRIP") {
      for (const item of section.items) {
        if (!trustItems.includes(item) && trustItems.length < 6) {
          trustItems.push(item);
        }
      }
    }
  }

  return {
    id: typeof rawPage.id === "string" && rawPage.id.length > 0 ? rawPage.id : slug,
    slug,
    title,
    brandName: resolveStorefrontBrandName(config),
    seoTitle: sanitizeDisclosureField(rawPage.seo?.title, 160),
    seoDescription: sanitizeDisclosureField(rawPage.seo?.description, 320),
    publishedAt: typeof rawPage.publishedAt === "string" ? rawPage.publishedAt : null,
    richText: parseSafeRichText(rawPage.bodyText),
    heroSection,
    trustItems,
    disclosures: extractMerchantDisclosures(config),
    showDisclosureSummary: DISCLOSURE_RELEVANT_SLUGS.has(slug),
  };
}
