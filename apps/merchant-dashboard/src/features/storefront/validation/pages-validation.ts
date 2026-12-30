import { hasDisallowedMarkupOrCss, hasDisallowedMarkupOrUnsafeUri } from "./theme-validation";

export type SupportedSectionType =
  | "ANNOUNCEMENT"
  | "HERO"
  | "FEATURED_COLLECTIONS"
  | "NEW_ARRIVALS"
  | "TRUST_POLICY_STRIP"
  | "FOOTER";

export const SECTION_TYPE_LABELS: Readonly<Record<SupportedSectionType, string>> = {
  ANNOUNCEMENT: "Announcement bar",
  HERO: "Hero banner",
  FEATURED_COLLECTIONS: "Featured collections",
  NEW_ARRIVALS: "New arrivals",
  TRUST_POLICY_STRIP: "Trust & policy strip",
  FOOTER: "Footer copyright",
};

export const SLUG_PATTERN = /^[a-z0-9]+(?:-[a-z0-9]+)*$/;
export const MAX_SECTIONS = 12;

export interface PageSectionFormItem {
  readonly localKey: string;
  readonly type: SupportedSectionType;
  readonly schemaVersion: number;
  readonly text?: string;
  readonly href?: string;
  readonly heading?: string;
  readonly subheading?: string;
  readonly ctaLabel?: string;
  readonly ctaHref?: string;
  readonly maxItems?: number;
  readonly itemsText?: string;
  readonly copyright?: string;
}

export interface PageFormState {
  readonly slug: string;
  readonly title: string;
  readonly seoTitle: string;
  readonly seoDescription: string;
  readonly bodyText: string;
  readonly sections: readonly PageSectionFormItem[];
}

export function defaultSectionItem(
  type: SupportedSectionType,
  localKey: string,
): PageSectionFormItem {
  switch (type) {
    case "ANNOUNCEMENT":
      return { localKey, type, schemaVersion: 1, text: "New seasonal release", href: "/products" };
    case "HERO":
      return {
        localKey,
        type,
        schemaVersion: 1,
        heading: "Curated essentials",
        subheading: "Explore featured catalog highlights.",
        ctaLabel: "Shop now",
        ctaHref: "/collections",
      };
    case "FEATURED_COLLECTIONS":
      return { localKey, type, schemaVersion: 1, heading: "Featured collections", maxItems: 4 };
    case "NEW_ARRIVALS":
      return { localKey, type, schemaVersion: 1, heading: "New arrivals", maxItems: 8 };
    case "TRUST_POLICY_STRIP":
      return {
        localKey,
        type,
        schemaVersion: 1,
        itemsText: "Transparent pricing\nVerified checkout",
      };
    case "FOOTER":
      return { localKey, type, schemaVersion: 1, copyright: "Storefront" };
  }
}

export function apiSectionToForm(
  section: {
    readonly id?: string;
    readonly type?: string;
    readonly props?: Readonly<Record<string, unknown>>;
    readonly schemaVersion?: number;
  },
  idx: number,
): PageSectionFormItem {
  const type = (section.type ?? "HERO") as SupportedSectionType;
  const props = section.props ?? {};
  const str = (key: string) => (typeof props[key] === "string" ? (props[key] as string) : "");
  const localKey = section.id ?? `sec-${idx}-${type}`;
  const schemaVersion = typeof section.schemaVersion === "number" ? section.schemaVersion : 1;
  switch (type) {
    case "ANNOUNCEMENT":
      return { localKey, type, schemaVersion, text: str("text"), href: str("href") };
    case "HERO":
      return {
        localKey,
        type,
        schemaVersion,
        heading: str("heading"),
        subheading: str("subheading"),
        ctaLabel: str("ctaLabel"),
        ctaHref: str("ctaHref"),
      };
    case "FEATURED_COLLECTIONS":
    case "NEW_ARRIVALS":
      return {
        localKey,
        type,
        schemaVersion,
        heading: str("heading"),
        maxItems: typeof props["maxItems"] === "number" ? (props["maxItems"] as number) : 4,
      };
    case "TRUST_POLICY_STRIP":
      return {
        localKey,
        type,
        schemaVersion,
        itemsText: Array.isArray(props["items"])
          ? (props["items"] as unknown[]).map((v) => String(v)).join("\n")
          : "",
      };
    case "FOOTER":
      return { localKey, type, schemaVersion, copyright: str("copyright") };
  }
}

export function formSectionToApi(item: PageSectionFormItem): {
  type: SupportedSectionType;
  schemaVersion: number;
  props: Record<string, unknown>;
} {
  switch (item.type) {
    case "ANNOUNCEMENT": {
      const props: Record<string, unknown> = { text: (item.text ?? "").trim() };
      const href = (item.href ?? "").trim();
      if (href) props["href"] = href;
      return { type: item.type, schemaVersion: item.schemaVersion, props };
    }
    case "HERO": {
      const props: Record<string, unknown> = { heading: (item.heading ?? "").trim() };
      const sub = (item.subheading ?? "").trim();
      const ctaLabel = (item.ctaLabel ?? "").trim();
      const ctaHref = (item.ctaHref ?? "").trim();
      if (sub) props["subheading"] = sub;
      if (ctaLabel) props["ctaLabel"] = ctaLabel;
      if (ctaHref) props["ctaHref"] = ctaHref;
      return { type: item.type, schemaVersion: item.schemaVersion, props };
    }
    case "FEATURED_COLLECTIONS":
    case "NEW_ARRIVALS":
      return {
        type: item.type,
        schemaVersion: item.schemaVersion,
        props: {
          heading: (item.heading ?? "").trim(),
          maxItems: Math.min(12, Math.max(1, Math.round(item.maxItems ?? 4))),
        },
      };
    case "TRUST_POLICY_STRIP":
      return {
        type: item.type,
        schemaVersion: item.schemaVersion,
        props: {
          items: (item.itemsText ?? "")
            .split(/\r?\n/)
            .map((line) => line.trim())
            .filter(Boolean),
        },
      };
    case "FOOTER":
      return {
        type: item.type,
        schemaVersion: item.schemaVersion,
        props: { copyright: (item.copyright ?? "").trim() },
      };
  }
}

function isSafeRelativeHref(value: string): boolean {
  return (
    value.startsWith("/") &&
    !value.startsWith("//") &&
    value.length <= 240 &&
    !hasDisallowedMarkupOrCss(value)
  );
}

export function validatePageFormClient(
  state: PageFormState,
  isCreate: boolean,
  reservedSlugs: readonly string[],
): readonly string[] {
  const errors: string[] = [];
  if (isCreate) {
    const slug = state.slug.trim().toLowerCase();
    if (slug.length < 2 || slug.length > 160 || !SLUG_PATTERN.test(slug)) {
      errors.push(
        "Page slug must use lowercase letters, digits, and single hyphens (2–160 chars).",
      );
    } else if (reservedSlugs.includes(slug)) {
      errors.push(`Slug '${slug}' is reserved for storefront system routes.`);
    }
  }

  const title = state.title.trim();
  if (title.length < 1 || title.length > 160) {
    errors.push("Page title must be between 1 and 160 characters.");
  } else if (hasDisallowedMarkupOrUnsafeUri(title)) {
    errors.push("Page title contains disallowed HTML, script, CSS, or unsafe URI schemes.");
  }

  const seoTitle = state.seoTitle.trim();
  if (seoTitle.length > 120 || (seoTitle.length > 0 && hasDisallowedMarkupOrUnsafeUri(seoTitle))) {
    errors.push("SEO title must be at most 120 safe plain-text characters.");
  }
  const seoDesc = state.seoDescription.trim();
  if (seoDesc.length > 320 || (seoDesc.length > 0 && hasDisallowedMarkupOrUnsafeUri(seoDesc))) {
    errors.push("SEO description must be at most 320 safe plain-text characters.");
  }

  if (state.bodyText.length > 10_000) {
    errors.push("Body content must be at most 10,000 characters.");
  } else if (state.bodyText.length > 0 && hasDisallowedMarkupOrUnsafeUri(state.bodyText)) {
    errors.push("Body content contains disallowed HTML, script, CSS, or unsafe URI schemes.");
  }

  if (state.sections.length > MAX_SECTIONS) {
    errors.push(`At most ${MAX_SECTIONS} sections are allowed per page.`);
  }

  state.sections.forEach((sec, idx) => {
    const label = `Section ${idx + 1} (${SECTION_TYPE_LABELS[sec.type]})`;
    switch (sec.type) {
      case "ANNOUNCEMENT": {
        const text = (sec.text ?? "").trim();
        if (!text || text.length > 200 || hasDisallowedMarkupOrUnsafeUri(text)) {
          errors.push(`${label}: text must be 1–200 safe plain-text characters.`);
        }
        const href = (sec.href ?? "").trim();
        if (href && !isSafeRelativeHref(href)) {
          errors.push(`${label}: link path must start with '/' and be relative.`);
        }
        break;
      }
      case "HERO": {
        const heading = (sec.heading ?? "").trim();
        if (!heading || heading.length > 140 || hasDisallowedMarkupOrUnsafeUri(heading)) {
          errors.push(`${label}: heading must be 1–140 safe plain-text characters.`);
        }
        const sub = (sec.subheading ?? "").trim();
        if (sub && (sub.length > 320 || hasDisallowedMarkupOrUnsafeUri(sub))) {
          errors.push(`${label}: subheading must be at most 320 safe plain-text characters.`);
        }
        const ctaLabel = (sec.ctaLabel ?? "").trim();
        if (ctaLabel && (ctaLabel.length > 48 || hasDisallowedMarkupOrUnsafeUri(ctaLabel))) {
          errors.push(`${label}: CTA label must be at most 48 safe plain-text characters.`);
        }
        const ctaHref = (sec.ctaHref ?? "").trim();
        if (ctaHref && !isSafeRelativeHref(ctaHref)) {
          errors.push(`${label}: CTA path must start with '/' and be relative.`);
        }
        break;
      }
      case "FEATURED_COLLECTIONS":
      case "NEW_ARRIVALS": {
        const heading = (sec.heading ?? "").trim();
        if (!heading || heading.length > 100 || hasDisallowedMarkupOrUnsafeUri(heading)) {
          errors.push(`${label}: heading must be 1–100 safe plain-text characters.`);
        }
        const maxItems = sec.maxItems ?? 0;
        if (!Number.isInteger(maxItems) || maxItems < 1 || maxItems > 12) {
          errors.push(`${label}: max items must be an integer between 1 and 12.`);
        }
        break;
      }
      case "TRUST_POLICY_STRIP": {
        const items = (sec.itemsText ?? "")
          .split(/\r?\n/)
          .map((line) => line.trim())
          .filter(Boolean);
        if (items.length < 1 || items.length > 6) {
          errors.push(`${label}: provide between 1 and 6 short items (one per line).`);
        } else if (items.some((line) => line.length > 80 || hasDisallowedMarkupOrUnsafeUri(line))) {
          errors.push(`${label}: each item must be at most 80 safe plain-text characters.`);
        }
        break;
      }
      case "FOOTER": {
        const copyright = (sec.copyright ?? "").trim();
        if (!copyright || copyright.length > 160 || hasDisallowedMarkupOrUnsafeUri(copyright)) {
          errors.push(`${label}: copyright must be 1–160 safe plain-text characters.`);
        }
        break;
      }
    }
  });

  return errors;
}

export function serializePageForm(state: PageFormState): string {
  return JSON.stringify({
    slug: state.slug.trim().toLowerCase(),
    title: state.title.trim(),
    seoTitle: state.seoTitle.trim(),
    seoDescription: state.seoDescription.trim(),
    bodyText: state.bodyText,
    sections: state.sections.map((s) => formSectionToApi(s)),
  });
}
