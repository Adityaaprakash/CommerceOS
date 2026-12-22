import type { Metadata } from "next";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { assertServerRuntime, type ServerStorefrontEnv } from "../config/env.server";
import { resolveStorefrontBrandName } from "../navigation/storefront-navigation";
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
  // Slice cleanly by code points so surrogate pairs are never split.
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

export interface BuildPublicRouteMetadataInput {
  readonly bootstrap: PublishedBootstrap;
  readonly env: ServerStorefrontEnv;
  readonly requestHeaders: Headers;
  readonly routeKind: MatchedPublicRouteKind;
  readonly canonicalPath: string;
  readonly query?: StorefrontQueryParamsInput;
  readonly pageTitle: string;
  readonly description: string;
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

  const cleanTitle =
    sanitizeSeoText(input.pageTitle, MAX_META_TITLE_CHARS) ??
    resolveStorefrontBrandName(input.bootstrap.config);
  const cleanDescription =
    sanitizeSeoText(input.description, MAX_META_DESCRIPTION_CHARS) ??
    `${resolveStorefrontBrandName(input.bootstrap.config)} storefront.`;

  return {
    title: { absolute: cleanTitle },
    description: cleanDescription,
    ...(policy.emitCanonical
      ? {
          alternates: {
            canonical: buildCanonicalUrl(origin, input.canonicalPath),
          },
        }
      : {}),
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
