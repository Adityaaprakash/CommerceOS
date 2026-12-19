import type { PublicMediaSummary } from "@commerceos/api-client";
import type { StorefrontMediaModel } from "./content-types";

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const ALLOWED_IMAGE_MIME = new Set<"image/jpeg" | "image/png">(["image/jpeg", "image/png"]);
const MAX_DIMENSION_PX = 8192;

export function isValidMediaId(raw: unknown): raw is string {
  return typeof raw === "string" && UUID_RE.test(raw.trim());
}

/**
 * Extracts a strictly validated tenant-scoped BFF media path (`/api/v1/storefront/media/{uuid}`)
 * from raw HTML/markdown attributes, rejecting external URLs, data URIs, and traversal paths.
 */
export function extractSafeBffMediaPath(rawUrl: unknown): string | null {
  if (typeof rawUrl !== "string") {
    return null;
  }
  const trimmed = rawUrl.trim();
  const prefix = "/api/v1/storefront/media/";
  if (!trimmed.toLowerCase().startsWith(prefix)) {
    return null;
  }
  const mediaId = trimmed.slice(prefix.length);
  if (!isValidMediaId(mediaId)) {
    return null;
  }
  return `${prefix}${mediaId.trim().toLowerCase()}`;
}

function normalizePositiveDimension(raw: unknown): number | null {
  if (typeof raw !== "number" || !Number.isInteger(raw)) {
    return null;
  }
  if (raw < 1 || raw > MAX_DIMENSION_PX) {
    return null;
  }
  return raw;
}

function cleanMediaAltText(rawAlt: unknown, fallbackAlt: string): string {
  if (typeof rawAlt === "string") {
    const cleaned = rawAlt.replace(/\s+/g, " ").trim();
    if (cleaned.length > 0) {
      return cleaned.slice(0, 180);
    }
  }
  return fallbackAlt.replace(/\s+/g, " ").trim().slice(0, 180) || "Storefront product image";
}

/**
 * Validates public media metadata against strict tenant-scoped BFF media paths (`/api/v1/storefront/media/{uuid}`).
 * Rejects arbitrary external URLs, protocol-relative URLs, data URIs, object keys, or mismatched media IDs
 * so media is never fetched from untrusted origins or cached cross-tenant via image optimizers.
 */
export function adaptStorefrontMedia(
  media: PublicMediaSummary | null | undefined,
  fallbackAlt: string,
): StorefrontMediaModel | null {
  if (!media || !isValidMediaId(media.mediaId)) {
    return null;
  }

  const normalizedId = media.mediaId.trim().toLowerCase();
  const expectedPath = `/api/v1/storefront/media/${normalizedId}`;
  const rawUrl = typeof media.url === "string" ? media.url.trim().toLowerCase() : expectedPath;

  if (rawUrl !== expectedPath) {
    return null;
  }

  let contentType: "image/jpeg" | "image/png" | null = null;
  if (typeof media.contentType === "string" && media.contentType.trim().length > 0) {
    const normalizedMime = media.contentType.split(";")[0]!.trim().toLowerCase();
    if (normalizedMime !== "image/jpeg" && normalizedMime !== "image/png") {
      return null;
    }
    if (ALLOWED_IMAGE_MIME.has(normalizedMime)) {
      contentType = normalizedMime;
    }
  }

  return {
    mediaId: normalizedId,
    src: expectedPath,
    alt: cleanMediaAltText(media.altText, fallbackAlt),
    width: normalizePositiveDimension(media.width),
    height: normalizePositiveDimension(media.height),
    contentType,
  };
}
