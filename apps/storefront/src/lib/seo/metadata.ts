import type { Metadata } from "next";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { assertServerRuntime, type ServerStorefrontEnv } from "../config/env.server";
import { resolveStorefrontBrandName } from "../navigation/storefront-navigation";
import type { StorefrontMediaModel } from "../storefront/content-types";
import { extractSafeBffMediaPath } from "../storefront/media";
import type {
  RichTextBlockNode,
  RichTextDocument,
  RichTextInlineNode,
} from "../storefront/rich-text";
import {
  buildCanonicalUrl,
  resolveTrustedCanonicalOrigin,
  type PublishedBootstrap,
} from "./canonical";
import {
  resolvePublicRouteIndexingPolicy,
  type MatchedPublicRouteKind,
  type StorefrontQueryParamsInput,
} from "./indexing-policy";

assertServerRuntime("apps/storefront/src/lib/seo/metadata");

const MAX_META_TITLE_CHARS = 120;
const MAX_META_DESCRIPTION_CHARS = 160;
const MAX_SOCIAL_IMAGES = 4;

export function sanitizeSeoText(raw: string | null | undefined, maxChars: number): string | null {
  if (typeof raw !== "string") {
    return null;
  }
  const collapsed = raw.replace(/\s+/g, " ").trim();
  if (collapsed.length === 0) {
    return null;
  }
  if (collapsed.length <= maxChars) {
    return collapsed;
  }
  const codePoints = Array.from(collapsed);
  if (codePoints.length <= maxChars) {
    return collapsed;
  }
  const truncated = codePoints
    .slice(0, Math.max(1, maxChars - 1))
    .join("")
    .trimEnd();
  return `${truncated}…`;
}

export function extractPlainTextFromRichText(
  doc: RichTextDocument | null | undefined,
  maxChars = MAX_META_DESCRIPTION_CHARS,
): string | null {
  if (!doc || !Array.isArray(doc.blocks) || doc.blocks.length === 0) {
    return null;
  }
  const parts: string[] = [];
  const collectInlines = (inlines: readonly RichTextInlineNode[]) => {
    for (const node of inlines) {
      if (node.type === "text" || node.type === "code") {
        if (node.value) parts.push(node.value);
      } else if (node.type === "strong" || node.type === "em" || node.type === "link") {
        collectInlines(node.children);
      }
    }
  };
  const collectBlock = (block: RichTextBlockNode) => {
    if (block.type === "paragraph" || block.type === "heading") {
      collectInlines(block.children);
    } else if (block.type === "blockquote") {
      for (const child of block.children) {
        collectBlock(child);
      }
    } else if (block.type === "list") {
      for (const item of block.items) {
        for (const child of item) {
          collectBlock(child);
        }
      }
    } else if (block.type === "pre") {
      if (block.value) parts.push(block.value);
    }
  };
  for (const block of doc.blocks) {
    collectBlock(block);
    if (parts.join(" ").length >= maxChars * 2) {
      break;
    }
  }
  return sanitizeSeoText(parts.join(" "), maxChars);
}

export function buildUnavailableStorefrontMetadata(
  title = "Storefront Temporarily Unavailable",
): Metadata {
  return {
    title: { absolute: title },
    robots: {
      index: false,
      follow: false,
    },
  };
}

interface SocialPreviewImageEntry {
  readonly url: string;
  readonly alt: string;
  readonly width?: number;
  readonly height?: number;
  readonly type?: string;
}

function resolveSocialPreviewImages(
  trustedOrigin: string,
  images: readonly (StorefrontMediaModel | null | undefined)[] | undefined,
  fallbackAlt: string,
): SocialPreviewImageEntry[] {
  if (!images || images.length === 0) {
    return [];
  }
  const resolved: SocialPreviewImageEntry[] = [];
  const seen = new Set<string>();
  for (const media of images) {
    if (!media || resolved.length >= MAX_SOCIAL_IMAGES) {
      continue;
    }
    const safePath = extractSafeBffMediaPath(media.src);
    if (!safePath) {
      continue;
    }
    const url = buildCanonicalUrl(trustedOrigin, safePath);
    if (seen.has(url)) {
      continue;
    }
    seen.add(url);
    resolved.push({
      url,
      alt: sanitizeSeoText(media.alt, 180) ?? fallbackAlt,
      ...(typeof media.width === "number" && media.width > 0 ? { width: media.width } : {}),
      ...(typeof media.height === "number" && media.height > 0 ? { height: media.height } : {}),
      ...(media.contentType ? { type: media.contentType } : {}),
    });
  }
  return resolved;
}

export interface BuildPublicRouteMetadataInput {
  readonly bootstrap: PublishedBootstrap;
  readonly env: ServerStorefrontEnv;
  readonly requestHeaders: Headers;
  readonly routeKind: MatchedPublicRouteKind;
  readonly canonicalPath: string;
  readonly query?: StorefrontQueryParamsInput;
  readonly pageTitle: string;
  readonly description: string;
  readonly images?: readonly (StorefrontMediaModel | null | undefined)[];
  readonly openGraphType?: "website" | "article";
}

export function buildPublicRouteMetadata(input: BuildPublicRouteMetadataInput): Metadata {
  assertServerRuntime("buildPublicRouteMetadata");

  const origin = resolveTrustedCanonicalOrigin({
    bootstrap: input.bootstrap,
    env: input.env,
    requestHeaders: input.requestHeaders,
  });

  const policy = resolvePublicRouteIndexingPolicy({
    routeKind: input.routeKind,
    query: input.query,
    allowPublicIndexing: Boolean(input.env.allowPublicIndexing),
  });

  const brandName = resolveStorefrontBrandName(input.bootstrap.config);
  const cleanTitle = sanitizeSeoText(input.pageTitle, MAX_META_TITLE_CHARS) ?? brandName;
  const cleanDescription =
    sanitizeSeoText(input.description, MAX_META_DESCRIPTION_CHARS) ?? `${brandName} storefront.`;
  const canonicalUrl = buildCanonicalUrl(origin, input.canonicalPath);
  const socialImages = resolveSocialPreviewImages(origin, input.images, cleanTitle);

  return {
    title: { absolute: cleanTitle },
    description: cleanDescription,
    ...(policy.emitCanonical
      ? {
          alternates: {
            canonical: canonicalUrl,
          },
        }
      : {}),
    openGraph: {
      type: input.openGraphType ?? "website",
      siteName: brandName,
      locale: "en_IN",
      title: cleanTitle,
      description: cleanDescription,
      ...(policy.emitCanonical ? { url: canonicalUrl } : {}),
      ...(socialImages.length > 0 ? { images: socialImages } : {}),
    },
    twitter: {
      card: socialImages.length > 0 ? "summary_large_image" : "summary",
      title: cleanTitle,
      description: cleanDescription,
      ...(socialImages.length > 0 ? { images: socialImages.map((img) => img.url) } : {}),
    },
    robots: {
      index: policy.index,
      follow: policy.follow,
    },
  };
}

export function resolveBrandAndTagline(config: StorefrontConfigResponse): {
  readonly brand: string;
  readonly tagline: string | null;
} {
  const brand = resolveStorefrontBrandName(config);
  const tagline = sanitizeSeoText(
    config.theme?.settings?.footer?.tagline,
    MAX_META_DESCRIPTION_CHARS,
  );
  return { brand, tagline };
}
